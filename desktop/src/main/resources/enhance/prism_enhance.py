"""
Prismatica Bridge's lyrics engine on the PC's GPU (docs/pc-bridge.md, "Lyrics enhancement on the PC").

Runs on PyTorch for the PC's GPU: AMD's ROCm build or the CUDA build for NVIDIA (whichever the setup installed).

Two jobs, one at a time, for the phone:
  separate  BS-PolarFormer (ZFTurbo, MIT) splits a song into its voice and the rest.
  align     Qwen3-ForcedAligner-0.6B (Qwen, Apache-2.0), full precision, gives each of the phone's units a start and
            an end in song time.

The bridge starts this once and keeps it running, so the models stay loaded. It talks JSON lines:
  stdin   one request per line
  stdout  one answer per line (nothing else is ever written there: libraries' prints go to stderr)
Audio goes through files of raw 16-bit little-endian interleaved PCM, which the bridge writes and reads.

  python prism_enhance.py --models DIR            serve (the first line out is {"ready": ...} or {"fatal": ...})
  python prism_enhance.py --models DIR --download fetch the models into DIR, checking their SHA-256, then exit
  python prism_enhance.py --models DIR --check    load both models, run a short job, report, exit
  python prism_enhance.py --models DIR --versions the models' versions (JSON), without loading anything

Requests and answers (one job at a time; "id" is the bridge's):
  {"op":"separate","id":1,"input":"in.pcm","rate":44100,"channels":2,"vocals":"v.pcm","instrumental":"i.pcm"}
     -> {"id":1,"progress":0.4} ... {"id":1,"ok":true,"frames":N,"seconds":3.1}
  {"op":"align","id":2,"input":"in.pcm","rate":16000,"channels":1,
   "pieces":[{"from":0,"to":205000,"units":["だ","れ",...]}, ...]}
     -> {"id":2,"ok":true,"pieces":[{"confidence":0.81,"times":[[startMs,endMs],...],"certainty":[0.62,...]}],"seconds":0.6}
  {"op":"cancel","id":1}   stops job 1 between pieces of work (its answer is {"id":1,"ok":false,"cancelled":true})
  {"op":"quit"}
A failed job answers {"id":..,"ok":false,"error":"..."}; the engine keeps serving.
"""
import argparse
import hashlib
import json
import os
import queue
import sys
import threading
import time
import traceback

# Set before torch loads (ROCm only reads them). hipBLASLt isn't dependable on Windows with AMD's cards: rocBLAS is used.
os.environ.setdefault("TORCH_BLAS_PREFER_HIPBLASLT", "0")
os.environ.setdefault("ROCBLAS_USE_HIPBLASLT", "0")
os.environ.setdefault("HF_HUB_DISABLE_TELEMETRY", "1")

# The answers' channel: the real stdout, kept for us alone. Everything else that prints goes to stderr. Both directions
# are UTF-8 whatever the console's code page (lyrics are in every script; Python's own default here is the ANSI page).
_OUT = os.fdopen(os.dup(sys.stdout.fileno()), "w", encoding="utf-8", newline="\n", buffering=1)
sys.stdin.reconfigure(encoding="utf-8", errors="replace")
sys.stderr.reconfigure(encoding="utf-8", errors="replace")
sys.stdout = sys.stderr
_out_lock = threading.Lock()


def answer(obj):
    with _out_lock:
        _OUT.write(json.dumps(obj, ensure_ascii=False) + "\n")
        _OUT.flush()


def log(*a):
    print("[prism-enhance]", *a, file=sys.stderr, flush=True)


# ---------------------------------------------------------------------------------------------------- the models
SEPARATOR = {
    "version": "bs-polarformer-f16/1",
    "files": {
        "model_bs_polarformer_float16.ckpt": (
            "https://github.com/ZFTurbo/Music-Source-Separation-Training/releases/download/v1.0.20/model_bs_polarformer_float16.ckpt",
            "fc8b72c3beb92caad4e14f180979c02ddf18a330182176cf6c7bb0eb6c685e87"),
        "model_bs_polarformer_float16.yaml": (
            "https://github.com/ZFTurbo/Music-Source-Separation-Training/releases/download/v1.0.20/model_bs_polarformer_float16.yaml",
            "0348205cb562a58e9724870a4cf43e5d2c49ae87258159b2827c4e42ed51b00d"),
    },
}
ALIGNER = {
    "version": "qwen3-forcedaligner-0.6b-bf16/1",
    "repo": "Qwen/Qwen3-ForcedAligner-0.6B",
    "revision": "c7cbfc2048c462b0d63a45797104fc9db3ad62b7",
    "dir": "qwen3-forcedaligner-0.6b",
    "weights_sha256": "47831d0e82f96b20e9034dba01a075ee06436654719f6a68289e49f1b65ce0e7",
}
# Each piece of the separator's work: 20 s, half of it overlapping the next (the measured quality setting).
SEP_CHUNK = 882000
SEP_OVERLAP = 441000
# The aligner's own limit is five minutes of audio a piece; the phone plans its pieces inside it.
ALIGN_MAX_MS = 300_000


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def download(models):
    import urllib.request
    os.makedirs(models, exist_ok=True)
    sep_dir = os.path.join(models, "separator")
    os.makedirs(sep_dir, exist_ok=True)
    for name, (url, digest) in SEPARATOR["files"].items():
        path = os.path.join(sep_dir, name)
        if os.path.exists(path) and sha256(path) == digest:
            log("have", name)
            continue
        log("downloading", url)
        part = path + ".part"
        with urllib.request.urlopen(url) as r, open(part, "wb") as f:
            while True:
                block = r.read(1 << 20)
                if not block:
                    break
                f.write(block)
        got = sha256(part)
        if got != digest:
            os.remove(part)
            raise RuntimeError(f"{name}: SHA-256 {got} is not the expected {digest}")
        os.replace(part, path)
    from huggingface_hub import snapshot_download
    target = os.path.join(models, ALIGNER["dir"])
    log("downloading", ALIGNER["repo"], "at", ALIGNER["revision"])
    for attempt in range(4):
        try:
            snapshot_download(ALIGNER["repo"], revision=ALIGNER["revision"], local_dir=target)
            break
        except Exception as e:  # a dropped connection: the download resumes where it stopped
            if attempt == 3:
                raise
            log("download interrupted, retrying:", e)
            time.sleep(3)
    got = sha256(os.path.join(target, "model.safetensors"))
    if got != ALIGNER["weights_sha256"]:
        raise RuntimeError(f"aligner weights: SHA-256 {got} is not the expected {ALIGNER['weights_sha256']}")
    log("models ready in", models)


# ---------------------------------------------------------------------------------------------------- the engine
class Cancelled(Exception):
    pass


class Engine:
    def __init__(self, models):
        import torch
        import torch.nn.functional as F
        self.torch = torch
        self.rocm = bool(getattr(torch.version, "hip", None))
        self.backend = "rocm" if self.rocm else "cuda"
        if not torch.cuda.is_available():
            raise RuntimeError(f"no GPU that PyTorch can use ({'ROCm' if self.rocm else 'CUDA'})")
        self.device_name = torch.cuda.get_device_name(0)
        if self.rocm:
            # MIOpen (ROCm's convolutions) prepares kernels for every new input shape, and every song has its own
            # length: 20-37 s before each alignment, every time a length is new. Only the aligner's small audio encoder
            # convolves; PyTorch's own convolution does it in 0.5 s for any length (RX 9070 XT). The separator has no
            # convolutions. cuDNN on NVIDIA has no such cost, so it stays on there.
            torch.backends.cudnn.enabled = False

        # PolarFormer's attention has q and k 128 wide and v 64 wide (PoPE). ROCm's fast attention kernels need one
        # width, so PyTorch quietly fell back to the plain path (12 GB, 5x slower). Padding v with zeros to q's width
        # and keeping v's columns of the output is the same attention exactly (CUDA's flash attention wants one width
        # too, so it's done on both).
        orig = F.scaled_dot_product_attention

        def sdpa(q, k, v, *a, **kw):
            dq, dv = q.shape[-1], v.shape[-1]
            if dv < dq:
                return orig(q, k, F.pad(v, (0, dq - dv)), *a, **kw)[..., :dv]
            return orig(q, k, v, *a, **kw)

        F.scaled_dot_product_attention = sdpa
        from pymss_core.modules.bs_roformer import transformer as roformer_transformer
        roformer_transformer.F.scaled_dot_product_attention = sdpa

        from pymss import MSSeparator
        sep_dir = os.path.join(models, "separator")
        self.separator = MSSeparator(
            model_type="bs_roformer",
            model_path=os.path.join(sep_dir, "model_bs_polarformer_float16.ckpt"),
            config_path=os.path.join(sep_dir, "model_bs_polarformer_float16.yaml"),
            device=self.backend, output_format="wav",
            inference_params={"batch_size": 1, "chunk_size": SEP_CHUNK, "overlap_size": SEP_OVERLAP},
        )
        self.sep_rate = int(self.separator.config.audio.get("sample_rate", 44100))

        from qwen_asr import Qwen3ForcedAligner
        self.aligner = Qwen3ForcedAligner.from_pretrained(
            os.path.join(models, ALIGNER["dir"]), dtype=torch.bfloat16, device_map="cuda:0")
        self.cancelled = set()

    # ---- audio files
    @staticmethod
    def read_pcm(path, channels):
        import numpy as np
        raw = np.fromfile(path, dtype="<i2")
        frames = len(raw) // channels
        return (raw[:frames * channels].astype(np.float32) / 32768.0).reshape(frames, channels)

    @staticmethod
    def write_pcm(path, audio):
        import numpy as np
        pcm = np.clip(np.rint(audio * 32767.0), -32768, 32767).astype("<i2")
        tmp = path + ".part"
        pcm.tofile(tmp)
        os.replace(tmp, path)

    def resample(self, audio, rate_in, rate_out):
        """audio (frames, channels) -> (frames', channels)."""
        if rate_in == rate_out:
            return audio
        import torchaudio.functional as AF
        t = self.torch.from_numpy(audio.T.copy())
        return AF.resample(t, rate_in, rate_out).numpy().T

    def check(self, job_id):
        if job_id in self.cancelled:
            raise Cancelled()

    # ---- separate
    def separate(self, req):
        import numpy as np
        job = req["id"]
        rate, channels = int(req["rate"]), int(req["channels"])
        mix = self.read_pcm(req["input"], channels)
        frames = len(mix)
        if frames == 0:
            raise RuntimeError("no audio")
        if channels == 1:
            mix = np.repeat(mix, 2, axis=1)
        elif channels > 2:
            mix = mix[:, :2]
        x = self.resample(mix, rate, self.sep_rate)

        def progress(done, total, _message=None):
            self.check(job)
            if total:
                answer({"id": job, "progress": round(min(1.0, done / total), 3)})

        self.separator.progress_callback = progress
        try:
            stems = self.separator.separate(x.T, pbar=False)
        finally:
            self.separator.progress_callback = None
        self.check(job)
        vocals = stems.get("vocals")
        other = stems.get("other", stems.get("instrumental"))
        if vocals is None:
            raise RuntimeError(f"the separator gave {sorted(stems)} and no vocals")
        if other is None:
            other = x - vocals
        out = []
        for stem in (vocals, other):
            s = self.resample(np.asarray(stem, dtype=np.float32), self.sep_rate, rate)
            # Exactly the input's length, at its rate and channel count.
            s = s[:frames] if len(s) >= frames else np.pad(s, ((0, frames - len(s)), (0, 0)))
            if channels == 1:
                s = s.mean(axis=1, keepdims=True)
            out.append(s)
        self.write_pcm(req["vocals"], out[0])
        self.write_pcm(req["instrumental"], out[1])
        return {"frames": frames}

    # ---- align
    def align(self, req):
        import numpy as np
        torch = self.torch
        job = req["id"]
        rate, channels = int(req["rate"]), int(req["channels"])
        audio = self.read_pcm(req["input"], channels).mean(axis=1, keepdims=True)
        a16 = self.resample(audio, rate, 16000)[:, 0]
        model = self.aligner.model
        processor = self.aligner.processor
        ts_id = self.aligner.timestamp_token_id
        seg_ms = self.aligner.timestamp_segment_time
        fix = self.aligner.aligner_processor.fix_timestamp
        pieces = req.get("pieces") or []
        results = []
        for n, piece in enumerate(pieces):
            self.check(job)
            units = [str(u) for u in piece.get("units") or []]
            start = max(0, int(piece.get("from", 0)))
            end = min(int(piece.get("to", 0)), start + ALIGN_MAX_MS)
            seg = a16[start * 16:max(start * 16, end * 16)]
            # Units the tokenizer can't spell (nothing left of them) can't be placed: they get no time.
            keep = [i for i, u in enumerate(units) if u.strip()]
            times = [[start, start] for _ in units]
            certainty = [0.0 for _ in units]
            confidence = 0.0
            if keep and len(seg) >= 1600:
                text = "<|audio_start|><|audio_pad|><|audio_end|>" + "".join(
                    units[i] + "<timestamp><timestamp>" for i in keep)
                inputs = processor(text=[text], audio=[seg], return_tensors="pt", padding=True)
                inputs = inputs.to(model.device).to(model.dtype)
                with torch.inference_mode():
                    logits = model.thinker(**inputs).logits[0]
                slots = inputs["input_ids"][0] == ts_id
                chosen = logits[slots].float()
                probs = torch.softmax(chosen, dim=-1).max(dim=-1).values
                confidence = float(probs.mean().item()) if probs.numel() else 0.0
                stamps = (chosen.argmax(dim=-1).cpu().numpy() * seg_ms)
                stamps = fix(stamps)
                picked = probs.cpu().numpy()
                for k, i in enumerate(keep):
                    s, e = int(stamps[2 * k]), int(stamps[2 * k + 1])
                    times[i] = [start + s, start + max(s, e)]
                    # How sure the model was of this unit: its start's and end's chosen probability, averaged. On a
                    # real song a line it couldn't place came out at 0.00-0.03, one it placed well at 0.3-0.8.
                    certainty[i] = round(float(picked[2 * k] + picked[2 * k + 1]) / 2, 3)
            results.append({"confidence": round(confidence, 4), "times": times, "certainty": certainty})
            answer({"id": job, "progress": round((n + 1) / max(1, len(pieces)), 3)})
        return {"pieces": results}


def serve(models):
    t = time.time()
    try:
        engine = Engine(models)
    except Exception as e:
        log(traceback.format_exc())
        answer({"fatal": f"{type(e).__name__}: {e}"})
        return 1
    import torch
    answer({
        "ready": True, "device": engine.device_name, "backend": engine.backend, "torch": torch.__version__,
        "separator": SEPARATOR["version"], "aligner": ALIGNER["version"], "load_seconds": round(time.time() - t, 1),
    })
    jobs = queue.Queue()

    def reader():
        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            try:
                req = json.loads(line)
            except ValueError:
                log("not JSON:", line[:200])
                continue
            op = req.get("op")
            if op == "cancel":
                engine.cancelled.add(req.get("id"))
            elif op == "quit":
                break
            else:
                jobs.put(req)
        jobs.put(None)

    threading.Thread(target=reader, daemon=True, name="requests").start()
    while True:
        req = jobs.get()
        if req is None:
            break
        job = req.get("id")
        if job in engine.cancelled:
            engine.cancelled.discard(job)
            answer({"id": job, "ok": False, "cancelled": True})
            continue
        t = time.time()
        try:
            if req.get("op") == "separate":
                result = engine.separate(req)
            elif req.get("op") == "align":
                result = engine.align(req)
            else:
                raise RuntimeError(f"unknown op {req.get('op')!r}")
            torch.cuda.synchronize()
            answer({"id": job, "ok": True, "seconds": round(time.time() - t, 2), **result})
        except Cancelled:
            answer({"id": job, "ok": False, "cancelled": True})
        except Exception as e:
            log(traceback.format_exc())
            answer({"id": job, "ok": False, "error": f"{type(e).__name__}: {e}"})
        finally:
            engine.cancelled.discard(job)
    quit_now()


def quit_now():
    """Ends the process without its libraries' teardown: ROCm's holds an exiting process for minutes (even os._exit
    runs it on Windows), and nothing is left to save."""
    _OUT.flush()
    sys.stderr.flush()
    if os.name == "nt":
        import ctypes
        k32 = ctypes.windll.kernel32
        k32.TerminateProcess(k32.GetCurrentProcess(), 0)
    os._exit(0)


def check(models):
    """Loads both models and runs each on 5 s of noise: the setup's last step."""
    import numpy as np
    import tempfile
    engine = Engine(models)
    d = tempfile.mkdtemp(prefix="prism-enhance-check-")
    try:
        rng = np.random.default_rng(1)
        Engine.write_pcm(os.path.join(d, "in.pcm"), rng.standard_normal((44100 * 5, 2)).astype("float32") * 0.05)
        t = time.time()
        engine.separate({"id": 0, "input": os.path.join(d, "in.pcm"), "rate": 44100, "channels": 2,
                         "vocals": os.path.join(d, "v.pcm"), "instrumental": os.path.join(d, "i.pcm")})
        sep = time.time() - t
        t = time.time()
        r = engine.align({"id": 0, "input": os.path.join(d, "v.pcm"), "rate": 44100, "channels": 2,
                          "pieces": [{"from": 0, "to": 5000, "units": ["hello", "world"]}]})
        ali = time.time() - t
        answer({"ok": True, "device": engine.device_name, "backend": engine.backend, "separate_seconds": round(sep, 2),
                "align_seconds": round(ali, 2), "units": len(r["pieces"][0]["times"])})
    finally:
        for f in os.listdir(d):
            os.remove(os.path.join(d, f))
        os.rmdir(d)
    return 0


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--models", required=True)
    p.add_argument("--download", action="store_true")
    p.add_argument("--check", action="store_true")
    p.add_argument("--versions", action="store_true")
    args = p.parse_args()
    if args.versions:
        answer({"separator": SEPARATOR["version"], "aligner": ALIGNER["version"]})
        return 0
    if args.download:
        download(args.models)
        answer({"ok": True})
        return 0
    if args.check:
        check(args.models)
        quit_now()
    return serve(args.models)


if __name__ == "__main__":
    sys.exit(main())

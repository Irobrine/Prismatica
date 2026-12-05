/*
 * Copyright (C) 2017 The Android Open Source Project
 * Copyright (C) 2010 Bill Cox, Sonic Library
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * C# port of androidx.media3.common.audio.Sonic (media3 1.11.1), 16-bit path (SonicShortImpl), for Prismatica's
 * PC bridge: the same buffering, integer math and end-of-stream flush, so frame counts match the phone's exactly.
 */
namespace PrismaticaBridge.Core.Dsp;

/// <summary>
/// Sonic time/pitch stretching for 16-bit interleaved PCM: a literal port of Media3's <c>Sonic</c> (Apache-2.0).
/// <see cref="QueueInput"/> takes everything it's given and releases what it can; part of the output comes out only at
/// <see cref="QueueEndOfStream"/>.
/// </summary>
public sealed class Sonic
{
    private const int MinimumPitch = 65;
    private const int MaximumPitch = 400;
    private const int AmdfFrequency = 4000;
    private const float MinimumSpeedupRate = 1.00001f;
    private const float MinimumSlowdownRate = 0.99999f;

    private readonly int _inputSampleRateHz;
    private readonly int _channelCount;
    private readonly float _speed;
    private readonly float _pitch;
    private readonly float _rate;
    private readonly int _minPeriod;
    private readonly int _maxPeriod;
    private readonly int _maxRequiredFrameCount;

    private int _inputFrameCount;
    private int _outputFrameCount;
    private int _pitchFrameCount;
    private int _oldRatePosition;
    private int _newRatePosition;
    private int _remainingInputToCopyFrameCount;
    private int _prevPeriod;
    private double _accumulatedSpeedAdjustmentError;

    private readonly short[] _downSampleBuffer;
    private short[] _inputBuffer;
    private short[] _outputBuffer;
    private short[] _pitchBuffer;
    private int _minDiff;
    private int _maxDiff;
    private int _prevMinDiff;

    public Sonic(int inputSampleRateHz, int channelCount, float speed, float pitch, int outputSampleRateHz)
    {
        _inputSampleRateHz = inputSampleRateHz;
        _channelCount = channelCount;
        _speed = speed;
        _pitch = pitch;
        _rate = (float)inputSampleRateHz / outputSampleRateHz;
        _minPeriod = inputSampleRateHz / MaximumPitch;
        _maxPeriod = inputSampleRateHz / MinimumPitch;
        _maxRequiredFrameCount = 2 * _maxPeriod;
        _downSampleBuffer = new short[_maxRequiredFrameCount];
        _inputBuffer = new short[_maxRequiredFrameCount * channelCount];
        _outputBuffer = new short[_maxRequiredFrameCount * channelCount];
        _pitchBuffer = new short[_maxRequiredFrameCount * channelCount];
    }

    /// <summary>Frames taken in but not processed until more input comes.</summary>
    public int PendingInputFrames => _inputFrameCount;

    /// <summary>Frames ready for <see cref="GetOutput"/>.</summary>
    public int OutputFrames
    {
        get
        {
            if (_outputFrameCount < 0) throw new InvalidOperationException();
            return _outputFrameCount;
        }
    }

    /// <summary>Takes all of <paramref name="input"/> (whole frames) and processes what it can.</summary>
    public void QueueInput(ReadOnlySpan<short> input)
    {
        int framesToWrite = input.Length / _channelCount;
        _inputBuffer = EnsureSpace(_inputBuffer, _inputFrameCount, framesToWrite);
        input[..(framesToWrite * _channelCount)].CopyTo(_inputBuffer.AsSpan(_inputFrameCount * _channelCount));
        _inputFrameCount += framesToWrite;
        ProcessStreamInput();
    }

    /// <summary>Writes up to <paramref name="output"/>'s length of the ready output; returns the frames written.</summary>
    public int GetOutput(Span<short> output)
    {
        if (_outputFrameCount < 0) throw new InvalidOperationException();
        int framesToRead = Math.Min(output.Length / _channelCount, _outputFrameCount);
        _outputBuffer.AsSpan(0, framesToRead * _channelCount).CopyTo(output);
        _outputFrameCount -= framesToRead;
        Array.Copy(_outputBuffer, framesToRead * _channelCount, _outputBuffer, 0, _outputFrameCount * _channelCount);
        return framesToRead;
    }

    /// <summary>Forces out what's queued (pads with silence, then drops what the silence made).</summary>
    public void QueueEndOfStream()
    {
        int remainingFrameCount = _inputFrameCount;
        double s = _speed / _pitch;
        double r = _rate * _pitch;
        int adjustedRemainingFrames = remainingFrameCount - _remainingInputToCopyFrameCount;
        int expectedOutputFrames = _outputFrameCount + (int)(
            (adjustedRemainingFrames / s + _remainingInputToCopyFrameCount + _accumulatedSpeedAdjustmentError + _pitchFrameCount) / r
            + 0.5);
        _accumulatedSpeedAdjustmentError = 0;

        _inputBuffer = EnsureSpace(_inputBuffer, _inputFrameCount, remainingFrameCount + 2 * _maxRequiredFrameCount);
        Array.Clear(_inputBuffer, remainingFrameCount * _channelCount, 2 * _maxRequiredFrameCount * _channelCount);
        _inputFrameCount += 2 * _maxRequiredFrameCount;
        ProcessStreamInput();
        if (_outputFrameCount > expectedOutputFrames) _outputFrameCount = Math.Max(expectedOutputFrames, 0);
        _inputFrameCount = 0;
        _remainingInputToCopyFrameCount = 0;
        _pitchFrameCount = 0;
    }

    /// <summary>Clears state for a new stream.</summary>
    public void Flush()
    {
        _inputFrameCount = 0;
        _outputFrameCount = 0;
        _pitchFrameCount = 0;
        _oldRatePosition = 0;
        _newRatePosition = 0;
        _remainingInputToCopyFrameCount = 0;
        _prevPeriod = 0;
        _accumulatedSpeedAdjustmentError = 0;
        _prevMinDiff = 0;
        _minDiff = 0;
        _maxDiff = 0;
    }

    // ---- Internal

    private short[] EnsureSpace(short[] buffer, int frameCount, int additionalFrameCount)
    {
        int currentCapacityFrames = buffer.Length / _channelCount;
        if (frameCount + additionalFrameCount <= currentCapacityFrames) return buffer;
        int newCapacityFrames = 3 * currentCapacityFrames / 2 + additionalFrameCount;
        var copy = new short[newCapacityFrames * _channelCount];
        Array.Copy(buffer, copy, Math.Min(buffer.Length, copy.Length));
        return copy;
    }

    private void CopyToOutput(int positionFrames, int frameCount)
    {
        _outputBuffer = EnsureSpace(_outputBuffer, _outputFrameCount, frameCount);
        Array.Copy(_inputBuffer, positionFrames * _channelCount, _outputBuffer, _outputFrameCount * _channelCount, frameCount * _channelCount);
        _outputFrameCount += frameCount;
    }

    private int CopyInputToOutput(int positionFrames)
    {
        int frameCount = Math.Min(_maxRequiredFrameCount, _remainingInputToCopyFrameCount);
        CopyToOutput(positionFrames, frameCount);
        _remainingInputToCopyFrameCount -= frameCount;
        return frameCount;
    }

    private int FindPitchPeriod(int positionFrames)
    {
        int period;
        int retPeriod;
        int skip = _inputSampleRateHz > AmdfFrequency ? _inputSampleRateHz / AmdfFrequency : 1;
        if (_channelCount == 1 && skip == 1)
        {
            period = FindPitchPeriodInRange(_inputBuffer, positionFrames, _minPeriod, _maxPeriod);
        }
        else
        {
            DownSampleInput(positionFrames, skip);
            period = FindPitchPeriodInRange(_downSampleBuffer, 0, _minPeriod / skip, _maxPeriod / skip);
            if (skip != 1)
            {
                period *= skip;
                int minP = period - skip * 4;
                int maxP = period + skip * 4;
                if (minP < _minPeriod) minP = _minPeriod;
                if (maxP > _maxPeriod) maxP = _maxPeriod;
                if (_channelCount == 1)
                {
                    period = FindPitchPeriodInRange(_inputBuffer, positionFrames, minP, maxP);
                }
                else
                {
                    DownSampleInput(positionFrames, 1);
                    period = FindPitchPeriodInRange(_downSampleBuffer, 0, minP, maxP);
                }
            }
        }
        retPeriod = IsPreviousPeriodBetter() ? _prevPeriod : period;
        _prevMinDiff = _minDiff;
        _prevPeriod = period;
        return retPeriod;
    }

    private bool IsPreviousPeriodBetter()
    {
        if (_minDiff == 0 || _prevPeriod == 0) return false;
        if (_maxDiff > _minDiff * 3) return false;
        if (_minDiff * 2 <= _prevMinDiff * 3) return false;
        return true;
    }

    private void DownSampleInput(int positionFrames, int skip)
    {
        var samples = _inputBuffer;
        int frameCount = _maxRequiredFrameCount / skip;
        int samplesPerValue = _channelCount * skip;
        positionFrames *= _channelCount;
        for (int i = 0; i < frameCount; i++)
        {
            int value = 0;
            for (int j = 0; j < samplesPerValue; j++) value += samples[positionFrames + i * samplesPerValue + j];
            value /= samplesPerValue;
            _downSampleBuffer[i] = (short)value;
        }
    }

    private int FindPitchPeriodInRange(short[] samples, int positionFrames, int minPeriod, int maxPeriod)
    {
        unchecked
        {
            int bestPeriod = 0;
            int worstPeriod = 255;
            int minDiff = 1;
            int maxDiff = 0;
            positionFrames *= _channelCount;
            for (int period = minPeriod; period <= maxPeriod; period++)
            {
                int diff = 0;
                for (int i = 0; i < period; i++)
                {
                    short sVal = samples[positionFrames + i];
                    short pVal = samples[positionFrames + period + i];
                    diff += Math.Abs(sVal - pVal);
                }
                if (diff * bestPeriod < minDiff * period)
                {
                    minDiff = diff;
                    bestPeriod = period;
                }
                if (diff * worstPeriod > maxDiff * period)
                {
                    maxDiff = diff;
                    worstPeriod = period;
                }
            }
            _minDiff = minDiff / bestPeriod;
            _maxDiff = maxDiff / worstPeriod;
            return bestPeriod;
        }
    }

    private void AdjustRate(float rate, int originalOutputFrameCount)
    {
        if (_outputFrameCount == originalOutputFrameCount) return;
        long newSampleRate = (long)(_inputSampleRateHz / rate);
        long oldSampleRate = _inputSampleRateHz;
        while (newSampleRate != 0 && oldSampleRate != 0 && newSampleRate % 2 == 0 && oldSampleRate % 2 == 0)
        {
            newSampleRate /= 2;
            oldSampleRate /= 2;
        }
        MoveNewSamplesToPitchBuffer(originalOutputFrameCount);
        for (int position = 0; position < _pitchFrameCount - 1; position++)
        {
            while ((_oldRatePosition + 1) * newSampleRate > _newRatePosition * oldSampleRate)
            {
                _outputBuffer = EnsureSpace(_outputBuffer, _outputFrameCount, 1);
                for (int i = 0; i < _channelCount; i++)
                    _outputBuffer[_outputFrameCount * _channelCount + i] =
                        Interpolate(_pitchBuffer, position * _channelCount + i, oldSampleRate, newSampleRate);
                _newRatePosition++;
                _outputFrameCount++;
            }
            _oldRatePosition++;
            if (_oldRatePosition == oldSampleRate)
            {
                _oldRatePosition = 0;
                if (_newRatePosition != newSampleRate) throw new InvalidOperationException("Sonic rate positions out of step");
                _newRatePosition = 0;
            }
        }
        RemovePitchFrames(_pitchFrameCount - 1);
    }

    private short Interpolate(short[] input, int inPos, long oldSampleRate, long newSampleRate)
    {
        short left = input[inPos];
        short right = input[inPos + _channelCount];
        long position = _newRatePosition * oldSampleRate;
        long leftPosition = _oldRatePosition * newSampleRate;
        long rightPosition = (_oldRatePosition + 1) * newSampleRate;
        long ratio = rightPosition - position;
        long width = rightPosition - leftPosition;
        return unchecked((short)((ratio * left + (width - ratio) * right) / width));
    }

    private void MoveNewSamplesToPitchBuffer(int originalOutputFrameCount)
    {
        int frameCount = _outputFrameCount - originalOutputFrameCount;
        _pitchBuffer = EnsureSpace(_pitchBuffer, _pitchFrameCount, frameCount);
        Array.Copy(_outputBuffer, originalOutputFrameCount * _channelCount, _pitchBuffer, _pitchFrameCount * _channelCount, frameCount * _channelCount);
        _outputFrameCount = originalOutputFrameCount;
        _pitchFrameCount += frameCount;
    }

    private void RemovePitchFrames(int frameCount)
    {
        if (frameCount == 0) return;
        Array.Copy(_pitchBuffer, frameCount * _channelCount, _pitchBuffer, 0, (_pitchFrameCount - frameCount) * _channelCount);
        _pitchFrameCount -= frameCount;
    }

    private int SkipPitchPeriod(int position, double speed, int period)
    {
        int newFrameCount;
        if (speed >= 2.0f)
        {
            double expectedFrameCount = period / (speed - 1.0) + _accumulatedSpeedAdjustmentError;
            newFrameCount = (int)PcmMath.RoundToLong(expectedFrameCount);
            _accumulatedSpeedAdjustmentError = expectedFrameCount - newFrameCount;
        }
        else
        {
            newFrameCount = period;
            double expectedInputToCopy = period * (2.0f - speed) / (speed - 1.0f) + _accumulatedSpeedAdjustmentError;
            _remainingInputToCopyFrameCount = (int)PcmMath.RoundToLong(expectedInputToCopy);
            _accumulatedSpeedAdjustmentError = expectedInputToCopy - _remainingInputToCopyFrameCount;
        }
        _outputBuffer = EnsureSpace(_outputBuffer, _outputFrameCount, newFrameCount);
        OverlapAdd(newFrameCount, _outputFrameCount, position, position + period);
        _outputFrameCount += newFrameCount;
        return newFrameCount;
    }

    private int InsertPitchPeriod(int position, double speed, int period)
    {
        int newFrameCount;
        if (speed < 0.5f)
        {
            double expectedFrameCount = period * speed / (1.0f - speed) + _accumulatedSpeedAdjustmentError;
            newFrameCount = (int)PcmMath.RoundToLong(expectedFrameCount);
            _accumulatedSpeedAdjustmentError = expectedFrameCount - newFrameCount;
        }
        else
        {
            newFrameCount = period;
            double expectedInputToCopy = period * (2.0f * speed - 1.0f) / (1.0f - speed) + _accumulatedSpeedAdjustmentError;
            _remainingInputToCopyFrameCount = (int)PcmMath.RoundToLong(expectedInputToCopy);
            _accumulatedSpeedAdjustmentError = expectedInputToCopy - _remainingInputToCopyFrameCount;
        }
        _outputBuffer = EnsureSpace(_outputBuffer, _outputFrameCount, period + newFrameCount);
        Array.Copy(_inputBuffer, position * _channelCount, _outputBuffer, _outputFrameCount * _channelCount, period * _channelCount);
        OverlapAdd(newFrameCount, _outputFrameCount + period, position + period, position);
        _outputFrameCount += period + newFrameCount;
        return newFrameCount;
    }

    private void OverlapAdd(int frameCount, int outPosition, int rampDownPosition, int rampUpPosition)
    {
        var output = _outputBuffer;
        var input = _inputBuffer;
        for (int i = 0; i < _channelCount; i++)
        {
            int o = outPosition * _channelCount + i;
            int u = rampUpPosition * _channelCount + i;
            int d = rampDownPosition * _channelCount + i;
            for (int t = 0; t < frameCount; t++)
            {
                output[o] = unchecked((short)((input[d] * (frameCount - t) + input[u] * t) / frameCount));
                o += _channelCount;
                d += _channelCount;
                u += _channelCount;
            }
        }
    }

    private void ChangeSpeed(double speed)
    {
        if (_inputFrameCount < _maxRequiredFrameCount) return;
        int frameCount = _inputFrameCount;
        int positionFrames = 0;
        do
        {
            if (_remainingInputToCopyFrameCount > 0)
            {
                positionFrames += CopyInputToOutput(positionFrames);
            }
            else
            {
                int period = FindPitchPeriod(positionFrames);
                if (speed > 1.0) positionFrames += period + SkipPitchPeriod(positionFrames, speed, period);
                else positionFrames += InsertPitchPeriod(positionFrames, speed, period);
            }
        } while (positionFrames + _maxRequiredFrameCount <= frameCount);
        RemoveProcessedInputFrames(positionFrames);
    }

    private void RemoveProcessedInputFrames(int positionFrames)
    {
        int remainingFrames = _inputFrameCount - positionFrames;
        Array.Copy(_inputBuffer, positionFrames * _channelCount, _inputBuffer, 0, remainingFrames * _channelCount);
        _inputFrameCount = remainingFrames;
    }

    private void ProcessStreamInput()
    {
        int originalOutputFrameCount = _outputFrameCount;
        double s = _speed / _pitch;
        float r = _rate * _pitch;
        if (s > MinimumSpeedupRate || s < MinimumSlowdownRate)
        {
            ChangeSpeed(s);
        }
        else
        {
            CopyToOutput(0, _inputFrameCount);
            _inputFrameCount = 0;
        }
        if (r != 1.0f) AdjustRate(r, originalOutputFrameCount);
    }
}

/// <summary>
/// Media3's <c>SonicAudioProcessor</c> around <see cref="Sonic"/> (16-bit): speed and pitch set before
/// <see cref="Configure"/>/<see cref="Flush"/>; a flush after a change makes a new Sonic. Inactive (pass-through, as
/// the phone leaves it out of the chain) when speed and pitch are within 0.0001 of 1 and the rate isn't changed.
/// </summary>
public sealed class SonicProcessor
{
    /// <summary>Output at the input's rate.</summary>
    public const int SampleRateNoChange = -1;
    private const float CloseThreshold = 0.0001f;

    private float _speed = 1f;
    private float _pitch = 1f;
    private int _pendingOutputSampleRate = SampleRateNoChange;
    private int _pendingInputRate = -1, _pendingChannels = -1, _pendingOutputRate = -1;
    private int _inputRate = -1, _outputRate = -1;
    private bool _pendingSonicRecreation;
    private Sonic? _sonic;
    private bool _inputEnded;
    private long _inputBytes;
    private long _outputBytes;
    private readonly List<short> _passThrough = new();

    public float Speed => _speed;
    public float Pitch => _pitch;

    public void SetSpeed(float speed)
    {
        if (!(speed > 0f)) throw new ArgumentOutOfRangeException(nameof(speed));
        if (_speed != speed) { _speed = speed; _pendingSonicRecreation = true; }
    }

    public void SetPitch(float pitch)
    {
        if (!(pitch > 0f)) throw new ArgumentOutOfRangeException(nameof(pitch));
        if (_pitch != pitch) { _pitch = pitch; _pendingSonicRecreation = true; }
    }

    public void SetOutputSampleRateHz(int sampleRateHz)
    {
        if (sampleRateHz != SampleRateNoChange && sampleRateHz <= 0) throw new ArgumentOutOfRangeException(nameof(sampleRateHz));
        _pendingOutputSampleRate = sampleRateHz;
    }

    /// <summary>Returns the output sample rate.</summary>
    public int Configure(int sampleRate, int channels)
    {
        _pendingInputRate = sampleRate;
        _pendingChannels = channels;
        _pendingOutputRate = _pendingOutputSampleRate == SampleRateNoChange ? sampleRate : _pendingOutputSampleRate;
        _pendingSonicRecreation = true;
        return _pendingOutputRate;
    }

    public bool IsActive => _pendingOutputRate != -1 &&
        !(Math.Abs(_speed - 1f) < CloseThreshold && Math.Abs(_pitch - 1f) < CloseThreshold && _pendingOutputRate == _pendingInputRate);

    public void Flush()
    {
        if (IsActive)
        {
            _inputRate = _pendingInputRate;
            _outputRate = _pendingOutputRate;
            if (_pendingSonicRecreation) _sonic = new Sonic(_inputRate, _pendingChannels, _speed, _pitch, _outputRate);
            else _sonic?.Flush();
        }
        _passThrough.Clear();
        _inputBytes = 0;
        _outputBytes = 0;
        _inputEnded = false;
    }

    /// <summary>Queues a buffer (all of it is taken).</summary>
    public void QueueInput(ReadOnlySpan<short> input)
    {
        if (input.Length == 0) return;
        _inputBytes += input.Length * 2L;
        if (IsActive && _sonic != null) _sonic.QueueInput(input);
        else foreach (var s in input) _passThrough.Add(s);
    }

    public void QueueEndOfStream()
    {
        if (IsActive) _sonic?.QueueEndOfStream();
        _inputEnded = true;
    }

    /// <summary>The output ready now, in samples.</summary>
    public int OutputSamples => IsActive && _sonic != null ? _sonic.OutputFrames * _pendingChannels : _passThrough.Count;

    /// <summary>Takes up to <paramref name="output"/>'s length of the ready output; returns the samples written.</summary>
    public int GetOutput(Span<short> output)
    {
        int n;
        if (IsActive && _sonic != null)
        {
            n = _sonic.GetOutput(output) * _pendingChannels;
        }
        else
        {
            n = Math.Min(output.Length, _passThrough.Count);
            for (int i = 0; i < n; i++) output[i] = _passThrough[i];
            _passThrough.RemoveRange(0, n);
        }
        _outputBytes += n * 2L;
        return n;
    }

    /// <summary>Takes all the ready output.</summary>
    public short[] GetOutput()
    {
        var a = new short[OutputSamples];
        GetOutput(a);
        return a;
    }

    public bool IsEnded => _inputEnded && OutputSamples == 0;

    /// <summary>Input frames processed since the flush (for scaling positions as Media3's getMediaDuration does).</summary>
    public long ProcessedInputFrames =>
        _inputBytes / 2 / Math.Max(_pendingChannels, 1) - (IsActive && _sonic != null ? _sonic.PendingInputFrames : 0);

    /// <summary>Output frames taken since the flush.</summary>
    public long OutputFramesTaken => _outputBytes / 2 / Math.Max(_pendingChannels, 1);

    public void Reset()
    {
        _speed = 1f; _pitch = 1f;
        _pendingInputRate = _pendingChannels = _pendingOutputRate = -1;
        _inputRate = _outputRate = -1;
        _pendingOutputSampleRate = SampleRateNoChange;
        _pendingSonicRecreation = false;
        _sonic = null;
        _passThrough.Clear();
        _inputBytes = _outputBytes = 0;
        _inputEnded = false;
    }
}

package com.prism.music.data

import com.prism.music.AppContainer
import com.prism.music.data.enhance.EnhanceModel

/**
 * The data files Prism downloads apart from music ([ModelStore]'s kanji readings dictionaries and Sing's models,
 * [com.prism.music.data.enhance.EnhanceModelStore]'s enhancement models), named by id so a backup can say which were
 * on the phone and a restore can offer to fetch them again ([Backup.dataDownloadsOffered]).
 */
object DataDownloads {
    /** One download a restore offers: [title] and [size] as Settings shows them. */
    sealed interface Item {
        val title: String
        val size: String

        data class Model(val model: ModelStore.Model) : Item {
            override val title get() = model.title
            override val size get() = ModelStore.Model.sizeText(model)
        }

        data class Enhance(val model: EnhanceModel) : Item {
            override val title get() = model.title
            override val size get() = EnhanceModel.sizeText(model)
        }
    }

    /** An enhancement model's id in a backup, kept apart from [ModelStore]'s. */
    private const val ENHANCE = "enhance:"

    /** Sing's engine is built per processor: a backup names it once, and a restore takes this phone's own. */
    internal const val SING_RUNTIME = "sing-runtime"

    private fun idOf(item: Item): String = when (item) {
        is Item.Model -> if (item.model in singRuntimes) SING_RUNTIME else item.model.id
        is Item.Enhance -> ENHANCE + item.model.id
    }

    private val singRuntimes = setOf(ModelStore.Model.SING_RUNTIME_ARM64, ModelStore.Model.SING_RUNTIME_ARMV7, ModelStore.Model.SING_RUNTIME_X86_64)

    /** The ids of what's on this phone now, for a backup. */
    fun readyIds(c: AppContainer): List<String> {
        val all = ModelStore.Model.entries.map { Item.Model(it) } + EnhanceModel.entries.map { Item.Enhance(it) }
        return all.filter { ready(c, it) }.map { idOf(it) }.distinct()
    }

    /**
     * What a backup's [ids] name, in order, as this phone would download them; ids this version doesn't know (or
     * Sing's engine, on a processor Sing can't run on) are left out.
     */
    fun items(ids: List<String>, singRuntime: () -> ModelStore.Model? = { ModelStore.Model.singRuntime() }): List<Item> =
        ids.distinct().mapNotNull { id ->
            when {
                id == SING_RUNTIME || ModelStore.Model.entries.any { it.id == id && it in singRuntimes } ->
                    singRuntime()?.let { Item.Model(it) }
                id.startsWith(ENHANCE) -> EnhanceModel.entries.firstOrNull { it.id == id.removePrefix(ENHANCE) }?.let { Item.Enhance(it) }
                else -> ModelStore.Model.entries.firstOrNull { it.id == id }?.let { Item.Model(it) }
            }
        }.distinct()

    fun ready(c: AppContainer, item: Item): Boolean = when (item) {
        is Item.Model -> c.models.ready(item.model)
        is Item.Enhance -> c.enhance.models.ready(item.model)
    }

    suspend fun download(c: AppContainer, item: Item): Boolean = when (item) {
        is Item.Model -> c.models.download(item.model)
        is Item.Enhance -> c.enhance.models.download(item.model)
    }
}

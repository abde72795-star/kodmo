package eu.kanade.tachiyomi.ui.reader.translate.free

import okhttp3.OkHttpClient

/** Every free engine the reader can use, in the order they are listed to the user. */
class FreeEngines(client: OkHttpClient) {
    val all: List<FreeEngine> = listOf(
        GoogleEngine(client),
        GoogleBatchEngine(client),
        MicrosoftEngine(client),
        YandexEngine(client),
        DeepLFreeEngine(client),
        DeepLWebEngine(client),
        BingEngine(client),
        MyMemoryEngine(client),
        LingvaEngine(client),
    )
}

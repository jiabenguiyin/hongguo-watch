package com.hongguo.watch.data.model

data class Audiobook(
    val id: String,
    val title: String,
    val cover: String = "",
    val author: String = "",
    val abstractText: String = "",
    val chapterCount: Int = 0,
    val score: String = "",
    val listenCountText: String = "",
    val tags: List<String> = emptyList(),
    val bookType: Int = 1,
    val isHumanNarrated: Boolean = false,
)

data class AudiobookTone(
    val toneId: Long,
    val title: String,
    val description: String = "",
    val isHuman: Boolean = false,
    val audioBookId: String = "",
)

data class AudiobookChapter(
    val id: String,
    val index: Int,
    val title: String,
    val bookId: String,
    val version: String = "",
)

data class AudiobookDetail(
    val book: Audiobook,
    val tones: List<AudiobookTone>,
    val defaultToneId: Long,
    val chapters: List<AudiobookChapter>,
)

data class AudiobookPage(
    val items: List<Audiobook>,
    val hasMore: Boolean = false,
    val nextOffset: Int = 0,
    val sessionId: String = "",
)

data class AudiobookStream(
    val url: String,
    val backupUrl: String = "",
    val decryptionKey: ByteArray? = null,
    val durationSec: Double = 0.0,
    val quality: Int = 128,
    val toneId: Long = 0L,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudiobookStream) return false
        return url == other.url &&
            backupUrl == other.backupUrl &&
            decryptionKey.contentEquals(other.decryptionKey) &&
            durationSec == other.durationSec &&
            quality == other.quality &&
            toneId == other.toneId
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + backupUrl.hashCode()
        result = 31 * result + (decryptionKey?.contentHashCode() ?: 0)
        result = 31 * result + durationSec.hashCode()
        result = 31 * result + quality
        result = 31 * result + toneId.hashCode()
        return result
    }
}

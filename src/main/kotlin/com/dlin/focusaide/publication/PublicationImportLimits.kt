package com.dlin.focusaide.publication

data class PublicationImportLimits(
    val maximumSourceBytes: Long = 200L * 1024 * 1024,
    val maximumExpandedBytes: Long = 1024L * 1024 * 1024,
    val maximumEntryBytes: Long = 256L * 1024 * 1024,
    val maximumEntries: Int = 20_000,
    val maximumCompressionRatio: Double = 1_000.0,
    val maximumEmbeddedImageBytes: Long = 8L * 1024 * 1024,
    val maximumEmbeddedImageTotalBytes: Long = 32L * 1024 * 1024,
    val maximumEmbeddedImagePixels: Long = 40_000_000,
    val maximumEmbeddedImageTotalPixels: Long = 40_000_000,
) {
    init {
        require(maximumSourceBytes > 0)
        require(maximumExpandedBytes > 0)
        require(maximumEntryBytes > 0)
        require(maximumEntries > 0)
        require(maximumCompressionRatio > 0)
        require(maximumEmbeddedImageBytes > 0)
        require(maximumEmbeddedImageTotalBytes > 0)
        require(maximumEmbeddedImagePixels > 0)
        require(maximumEmbeddedImageTotalPixels > 0)
    }
}

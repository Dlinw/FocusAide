package com.dlin.focusaide.publication

object PublicationImporters {
    fun default(): PublicationImporter = CompositePublicationImporter(
        listOf(EpubPublicationImporter(), TxtPublicationImporter()),
    )
}

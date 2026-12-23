package com.indagium.utils

import com.indagium.model.AnnBlock
import com.indagium.model.Annotations
import java.util.UUID

// Pure remapping of the source ids that a note's row references cite.

/** The ids of the tabs whose rows [blocks] cite as another file's (a shared note's references, or a private note that stopped being shared). */
internal fun List<AnnBlock>.citedSourceTabIds(): Set<String> =
    asSequence().filterIsInstance<AnnBlock.LogRef>().mapNotNullTo(HashSet()) { it.sourceTabId }

internal fun Annotations.mapLogRefs(fn: (AnnBlock.LogRef) -> AnnBlock.LogRef): Annotations =
    copy(blocks = blocks.map { if (it is AnnBlock.LogRef) fn(it) else it })

private const val PENDING_CITATION_SOURCE_PREFIX = "citation-"

internal fun freshCitationSourceId(): String = "$PENDING_CITATION_SOURCE_PREFIX${UUID.randomUUID()}"

internal fun pendingCitationSourceId(id: String, idInUse: Boolean): String =
    id.takeIf { !idInUse && it.startsWith(PENDING_CITATION_SOURCE_PREFIX) } ?: freshCitationSourceId()

/** Imported archive notes have no source descriptors. Keep their excerpts and detach external IDs. */
internal fun Annotations.detachUnverifiedCitationSources(): Annotations {
    val cited = blocks.citedSourceTabIds()
    if (cited.isEmpty()) return this
    return remapCitationSources(cited.associateWith { freshCitationSourceId() })
}

internal fun Annotations.remapCitationSources(destinations: Map<String, String>): Annotations = mapLogRefs { ref ->
    val destination = destinations[ref.sourceTabId]
    if (destination == null || destination == ref.sourceTabId) ref else ref.copy(sourceTabId = destination)
}

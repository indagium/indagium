package com.indagium.codec

import java.util.Base64

// The positional, "|"-joined base64 token fields every persisted token is built from.

internal fun String.fieldToken(): String = if (isEmpty()) "~" else b64()

private fun String.fieldValue(): String = if (this == "~") "" else unb64()

internal fun tokenFields(vararg values: String): String = values.joinToString("|") { it.fieldToken() }

internal fun String.tokenFields(): List<String> = split("|", limit = Int.MAX_VALUE).map { it.fieldValue() }

// Decodes ONE positional field without touching its siblings. tokenFields() above decodes every
// field eagerly, so a single corrupt field there poisons the whole read — which matters for
// AppState.readSourceFingerprint: it only ever wants index 4 (the sourcePath fingerprint), and
// under the three-state SourceFingerprint contract a failed read means "cannot prove ownership"
// (Unreadable), which hides the note and makes resolveNoteTarget skip its slot. Going through
// tokenFields() there would let a corrupt PREFIX — a field the fingerprint has nothing to do with —
// hide a note that demonstrably does belong to this log. Isolating the decode keeps that blast
// radius to the one field actually being asked about. Returns null when the field is absent
// (legacy shorter token) or blank; THROWS when that field itself is corrupt, so the caller can tell
// "nothing recorded" apart from "recorded but unreadable" — the whole point of the split.
internal fun String.tokenFieldAt(index: Int): String? =
    split("|", limit = Int.MAX_VALUE).getOrNull(index)?.fieldValue()?.takeIf { it.isNotBlank() }

internal fun String.encodedList(): List<String> =
    if (isBlank()) emptyList() else split(",").filter { it.isNotBlank() }.map { it.unb64() }

internal fun String.encodedSet(): Set<String> = encodedList().toSet()

internal fun String.b64(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(toByteArray(Charsets.UTF_8))

internal fun String.unb64(): String =
    String(Base64.getUrlDecoder().decode(this), Charsets.UTF_8)

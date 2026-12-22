package com.indagium.ai

/**
 * How a model is asked to think: not at all, with a token budget (3.7 to 4.5), or adaptively with an effort level (4.6 and
 * later, where `{"type":"enabled","budget_tokens"}` is deprecated and from 4.7 on rejected).
 */
internal enum class AnthropicThinking { NONE, BUDGET, ADAPTIVE }

/** What the Messages API accepts for one model id. From 4.7 on `temperature` is rejected and the `xhigh` effort exists. */
internal data class AnthropicModelSupport(val thinking: AnthropicThinking, val sinceVersion47: Boolean)

private val NO_THINKING = AnthropicModelSupport(AnthropicThinking.NONE, sinceVersion47 = false)

// "claude-3-7-sonnet-20250219": the version precedes the family name.
private val VERSION_FIRST_ID = Regex("claude-(\\d)(?:[-.](\\d)(?!\\d))?-(?:opus|sonnet|haiku)")

// "claude-sonnet-4-5-20250929", "claude-fable-5-2". A date after the version is not a minor version: "claude-opus-4-20250514" is 4.0.
private val FAMILY_FIRST_ID = Regex("claude-([a-z]+)(?:-(\\d{1,2})(?!\\d)(?:[-.](\\d{1,2})(?!\\d))?)?")

private val BUDGET_ERA_FAMILIES = setOf("opus", "sonnet", "haiku")

/**
 * Reads the family and version out of a model id, prefixed (`anthropic.`) and suffixed (`@date`) ids included.
 * A family or version newer than the ones known here takes the adaptive path; an id that is not a Claude model takes none.
 */
internal fun anthropicModelSupport(model: String): AnthropicModelSupport {
    VERSION_FIRST_ID.find(model)?.let { match ->
        return supportOf(match.groupValues[1].toInt(), match.groupValues[2].toIntOrNull() ?: 0)
    }
    val match = FAMILY_FIRST_ID.find(model) ?: return NO_THINKING
    val family = match.groupValues[1]
    if (family == "instant") return NO_THINKING
    val major = match.groupValues[2].toIntOrNull()
    return if (major == null || family !in BUDGET_ERA_FAMILIES && major < CURRENT_MAJOR) {
        AnthropicModelSupport(AnthropicThinking.ADAPTIVE, sinceVersion47 = true)
    } else {
        supportOf(major, match.groupValues[3].toIntOrNull() ?: 0)
    }
}

private fun supportOf(major: Int, minor: Int): AnthropicModelSupport {
    val version = major * VERSION_SCALE + minor
    val thinking = when {
        version >= FIRST_ADAPTIVE_VERSION -> AnthropicThinking.ADAPTIVE
        version >= FIRST_THINKING_VERSION -> AnthropicThinking.BUDGET
        else -> AnthropicThinking.NONE
    }
    return AnthropicModelSupport(thinking, sinceVersion47 = version >= NO_TEMPERATURE_VERSION)
}

// A version is major * VERSION_SCALE + minor.
private const val VERSION_SCALE = 100
private const val FIRST_THINKING_VERSION = 307
private const val FIRST_ADAPTIVE_VERSION = 406
private const val NO_TEMPERATURE_VERSION = 407
private const val CURRENT_MAJOR = 5

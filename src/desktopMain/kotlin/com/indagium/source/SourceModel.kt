package com.indagium.source

import com.indagium.model.SourceLogConfiguration
import java.security.MessageDigest

/** Bumped whenever the shape of [SourceIndex] (or the matcher-building rules that feed it)
 *  changes in a way that makes a previously-persisted index stale. Task 1 doesn't persist
 *  anything yet, but later tasks compare this against a saved value to decide whether a cached
 *  index must be rebuilt rather than merely refreshed. */
const val SOURCE_INDEX_VERSION = 19

enum class SourceSetKind {
    PRODUCTION,
    TEST,
    GENERATED,
    UNKNOWN,
}

/** Executable source operations.  These are deliberately separate from log matches: a log is an
 * observation inside a method, while CALL/RETURN are structural operations that the trace solver
 * can walk without turning a log row into an arrow. */
enum class SourceOperationKind {
    LOG,
    CALL,
    RETURN,
    THROW,
    ASYNC_DISPATCH,
    BRANCH,
    MERGE,
}

enum class ReceiverRole {
    THIS,
    FIELD,
    PROPERTY,
    PARAMETER,
    LOCAL,
    STATIC,
    UNKNOWN,
}

enum class InvocationKind {
    SYNCHRONOUS,
    COROUTINE_LAUNCH,
    CALLBACK_REGISTRATION,
    EXECUTOR_DISPATCH,
    BINDER_OR_RPC,
    UNKNOWN_ASYNC,
    UNKNOWN,
}

// Widens a signed Byte to its unsigned Int value before hex-formatting it.
private const val BYTE_MASK = 0xff

fun sourceStableId(kind: String, filePath: String, offset: Int, discriminator: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(
        "$kind|$filePath|$offset|$discriminator".toByteArray(Charsets.UTF_8),
    )
    return digest.take(12).joinToString("") { (it.toInt() and BYTE_MASK).toString(16).padStart(2, '0') }
}

/** Generic message matchers are capped at 0.3, so this admits only specific tagged resolution. */
const val MIN_SOURCE_ENRICHMENT_CONFIDENCE = 0.4

/**
 * A conservative, statically-resolved call made directly by an indexed method.
 *
 * Entries are emitted only when the receiver, target owner, method name and arity identify one
 * method in the indexed source tree.  This intentionally excludes speculative overload and
 * dynamic-dispatch guesses: callers can safely render these as source-inferred edges.
 */
data class SourceDirectCall(
    val targetFilePath: String,
    val targetOwnerType: String,
    val targetMethodName: String,
    val targetMethodSignature: String,
    val targetDeclaredReturnType: String?,
    val callLine: Int,
    /** Variable assigned from this call when the source uses `val result = receiver.call()`. */
    val resultVariable: String? = null,
    /** Lexical owner of the method that made this call. */
    val sourceOwnerType: String? = null,
    /** True when this edge was discovered from a caller of the log-owning method. */
    val isCallback: Boolean = false,
    val callSiteId: String? = null,
    val callerMethodId: String? = null,
    val targetMethodId: String? = null,
    val callOffset: Int = 0,
    val receiverExpression: String? = null,
    val receiverVariable: String? = null,
    val receiverDeclaredType: String? = null,
    val receiverRole: ReceiverRole = ReceiverRole.UNKNOWN,
    val invocationKind: InvocationKind = InvocationKind.UNKNOWN,
    val resolutionConfidence: Double = 1.0,
)

data class IndexedSourceMethod(
    val id: String,
    val filePath: String,
    val ownerType: String?,
    val name: String,
    val signature: String,
    val declaredReturnType: String?,
    val startOffset: Int,
    val endOffsetExclusive: Int,
    val sourceSet: SourceSetKind = SourceSetKind.PRODUCTION,
    /** True for a callback body synthesized by the lightweight source indexer. */
    val synthetic: Boolean = false,
)

data class IndexedSourceCall(
    val id: String,
    val callerMethodId: String,
    val candidateCalleeMethodIds: List<String>,
    val receiverExpression: String?,
    val receiverVariable: String?,
    val receiverDeclaredType: String?,
    val receiverRole: ReceiverRole,
    val callOffset: Int,
    val callLine: Int,
    val resultVariable: String?,
    val invocationKind: InvocationKind,
    val resolutionConfidence: Double,
)

/** Persisted, source-ordered operation used by the bounded interprocedural trace solver. */
data class IndexedSourceOperation(
    val id: String,
    val methodId: String,
    val kind: SourceOperationKind,
    val sourceOrder: Int,
    val sourceLine: Int,
    val callSiteId: String? = null,
    val logSiteId: String? = null,
    val successorIds: List<String> = emptyList(),
)

/** One Android logging call site discovered by [SourceIndexer.build].
 *
 * [tag] is the resolved TAG string, or null when it couldn't be resolved (e.g. a Timber call
 * with no preceding `.tag(...)`, or a `Log.d(someVariable, ...)` call whose first arg isn't a
 * literal and isn't a locally-defined constant).
 *
 * [matcher] is a regex pattern string (not a compiled [Regex] — callers compile it once and
 * cache the result, see [LogSourceResolver]) built from the call's message template: literal
 * segments are `\Q...\E`-quoted and joined with `.*?` for the dynamic "holes" (interpolations,
 * concatenated variables, etc).
 */
data class LogCallSite(
    val filePath: String,
    val tag: String?,
    val methodName: String,
    val methodStartLine: Int,
    val methodEndLine: Int,
    val callLine: Int,
    val matcher: String,
    val literalLen: Int,
    // Direct Log/Timber sites remain valid when custom-wrapper settings change. Wrapper sites
    // must be hidden until their folder is reindexed with the current configuration.
    val configurationDependent: Boolean = false,
    /** Fully-qualified lexical owner (for example `com.example.SyncService`), when known. */
    val owningType: String? = null,
    /** Source declaration header for [methodName], preserved for source-only diagram labels. */
    val methodSignature: String = "",
    /** Declared Kotlin/Java return type; runtime values are deliberately never inferred here. */
    val declaredReturnType: String? = null,
    /** High-confidence direct calls made by the enclosing method. */
    val directCalls: List<SourceDirectCall> = emptyList(),
    /** Identifiers whose values are interpolated/concatenated into this log message. */
    val loggedValueNames: Set<String> = emptySet(),
    val id: String = "",
    val methodId: String? = null,
    /** Absolute source offset of the logging call, used for stable operation ordering. */
    val sourceOffset: Int = 0,
    val sourceSet: SourceSetKind = SourceSetKind.PRODUCTION,
)

/** Snapshot of a source file's on-disk state at index-build time, used by later tasks to detect
 *  when a file has changed since it was scanned without re-reading its contents. */
data class FileMeta(val mtime: Long, val size: Long, val sha256: String? = null)

data class SourceIndex(
    val version: Int,
    val roots: List<String>,
    val sites: List<LogCallSite>,
    val fileMeta: Map<String, FileMeta>,
    val builtAt: Long,
    // Per-root last-reindex timestamp — reindexing is per source folder (AppState.reindexSources),
    // so unlike [builtAt] (stamped whenever any one root is merged in) this is what the Settings UI
    // shows as "indexed N ago" for a given folder.
    val rootBuiltAt: Map<String, Long> = emptyMap(),
    // Fingerprint of the source logging configuration used for each root. A mismatch means
    // configuration-dependent wrapper sites are not current until that root is reindexed.
    val rootConfigFingerprints: Map<String, String> = emptyMap(),
    val methods: List<IndexedSourceMethod> = emptyList(),
    val calls: List<IndexedSourceCall> = emptyList(),
    val operations: List<IndexedSourceOperation> = emptyList(),
    val revision: String = "",
)

/** A candidate source site for a resolved log line. [stale] is always false in Task 1 — later
 *  tasks compute it by comparing the site's file against its recorded [FileMeta]. */
data class SourceMatch(
    val site: LogCallSite,
    val confidence: Double,
    val stale: Boolean = false,
)

data class SourceIndexStatus(
    val fileCount: Int = 0,
    val siteCount: Int = 0,
    val builtAt: Long = 0L,
    val changedFileCount: Int = 0,
    val configurationChanged: Boolean = false,
)

/** Host state for the source-code popup (Task 4): the resolved candidates for whichever log row
 *  triggered it, and which one is currently shown. [selected] is an index into [matches]. */
data class SourceCodeView(
    val matches: List<SourceMatch>,
    val selected: Int = 0,
)

/** Stable per-root fingerprint for the settings that affect source-call extraction. */
fun sourceConfigurationFingerprint(
    configurations: List<SourceLogConfiguration>,
    autoDiscoveryEnabled: Boolean = true,
): String {
    val canonical = buildString {
        append("autoDiscovery=").append(autoDiscoveryEnabled).append('\n')
        append(configurations.sortedBy { it.id }.joinToString("\n") { config ->
            buildString {
                append(config.id).append('|').append(config.name)
                config.wrapperRules.sortedWith(compareBy({ it.ownerType }, { it.methodName }, { it.tagArgumentIndex }, { it.messageArgumentIndex }))
                    .forEach { rule ->
                        append('|').append(rule.ownerType).append('|').append(rule.methodName)
                            .append('|').append(rule.tagArgumentIndex).append('|').append(rule.messageArgumentIndex)
                            .append('|').append(rule.throwableArgumentIndex ?: -1)
                    }
            }
        })
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(
        "source-index-$SOURCE_INDEX_VERSION\n$canonical".toByteArray(Charsets.UTF_8),
    )
    return digest.joinToString("") { "%02x".format(it) }
}

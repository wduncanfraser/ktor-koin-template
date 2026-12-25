package com.example.core.api

import com.example.core.domain.VersionPrecondition

/**
 * Entity tags (RFC 9110) for versioned resources: a resource's `ETag` is its version in double quotes, always strong.
 */
object EntityTags {
    private const val WEAK_PREFIX = "W/"

    /** The `ETag` of a resource at [version]. */
    fun of(version: Long): String = "\"$version\""

    /**
     * The precondition an `If-Match` header states, or null without one. `*` is [VersionPrecondition.AnyVersion].
     * Otherwise it's the versions of the listed tags; comparison is strong, so a weak tag never matches, nor does one
     * that isn't a version this service issued. The header's syntax was already checked against the contract.
     *
     * Returns null when [ifMatch] is null.
     */
    fun parseIfMatch(ifMatch: String?): VersionPrecondition? = ifMatch?.trim()?.let { header ->
        if (header == "*") {
            VersionPrecondition.AnyVersion
        } else {
            VersionPrecondition.OneOf(
                header.split(',')
                    .map(String::trim)
                    .filterNot { it.startsWith(WEAK_PREFIX) }
                    .mapNotNull { tag -> tag.removeSurrounding("\"").toLongOrNull()?.takeIf { of(it) == tag } }
                    .toSet(),
            )
        }
    }
}

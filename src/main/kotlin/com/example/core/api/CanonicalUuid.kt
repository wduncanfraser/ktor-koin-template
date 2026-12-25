package com.example.core.api

import java.util.UUID

private val CANONICAL_UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

/**
 * [raw] as a UUID if it's in the canonical hyphenated form (in either case), otherwise null. [UUID.fromString] also
 * takes short groups, so `1-1-1-1-1` and an id with a group's leading zeros dropped would name the same resource as
 * its canonical form: one resource would have several URLs.
 */
fun parseCanonicalUuid(raw: String): UUID? = if (CANONICAL_UUID.matches(raw)) UUID.fromString(raw) else null

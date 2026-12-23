package com.example.core.validation

import io.konform.validation.ValidationBuilder

const val ITEM_NAME_MAX_LENGTH = 255

fun ValidationBuilder<String>.itemName() {
    nonEmpty()
    maxCodePoints(ITEM_NAME_MAX_LENGTH)
}

/** At least one character. */
fun ValidationBuilder<String>.nonEmpty() =
    constrain("Must have at least 1 character.") { it.isNotEmpty() } userContext ErrorCode.INVALID_SIZE

/**
 * A length limit in Unicode code points, as JSON Schema's `maxLength` and Postgres' `varchar(n)` count. konform's
 * `maxLength` counts UTF-16 units, so an emoji would count twice.
 */
fun ValidationBuilder<String>.maxCodePoints(length: Int) =
    constrain("Must have at most $length characters.") {
        it.codePointCount(0, it.length) <= length
    } userContext ErrorCode.INVALID_SIZE

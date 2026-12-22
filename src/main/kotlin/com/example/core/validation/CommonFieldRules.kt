package com.example.core.validation

import io.konform.validation.ValidationBuilder
import io.konform.validation.constraints.minLength

const val ITEM_NAME_MAX_LENGTH = 255

fun ValidationBuilder<String>.itemName() {
    minLength(1)
    maxCodePoints(ITEM_NAME_MAX_LENGTH)
}

/**
 * A length limit in Unicode code points, as JSON Schema's `maxLength` and Postgres' `varchar(n)` count. konform's
 * `maxLength` counts UTF-16 units, so an emoji would count twice.
 */
fun ValidationBuilder<String>.maxCodePoints(length: Int) =
    constrain("must have at most $length characters") { it.codePointCount(0, it.length) <= length }

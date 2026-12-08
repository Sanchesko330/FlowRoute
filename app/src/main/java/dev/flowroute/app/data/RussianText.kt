package dev.flowroute.app.data

fun ruCount(count: Int, one: String, few: String, many: String): String {
    val value = kotlin.math.abs(count.toLong())
    val form = when {
        value % 100 in 11..14 -> many
        value % 10 == 1L -> one
        value % 10 in 2..4 -> few
        else -> many
    }
    return "$count $form"
}

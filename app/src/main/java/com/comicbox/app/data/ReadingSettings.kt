package com.comicbox.app.data

import android.content.Context
import com.comicbox.app.R

enum class LibrarySort(val label: Int) {
    ADDED_NEWEST(R.string.sort_newest), ADDED_OLDEST(R.string.sort_oldest),
    TITLE(R.string.sort_title), LAST_OPENED(R.string.sort_opened);
    fun apply(comics: List<Comic>): List<Comic> = when (this) {
        ADDED_NEWEST -> comics.sortedWith(compareByDescending<Comic> { it.addedAt }.thenBy { it.id })
        ADDED_OLDEST -> comics.sortedWith(compareBy<Comic> { it.addedAt }.thenBy { it.id })
        TITLE -> comics.sortedWith(compareBy<Comic> { it.title.lowercase(java.util.Locale.ROOT) }.thenBy { it.id })
        LAST_OPENED -> comics.sortedWith(compareByDescending<Comic> { it.lastOpenedAt }.thenByDescending { it.addedAt }.thenBy { it.id })
    }
}
enum class ProgressMode(val label: Int) {
    DEFAULT(R.string.tracking_default), ON(R.string.tracking_on), OFF(R.string.tracking_off)
}
class ReadingSettings(context: Context) {
    private val preferences = context.getSharedPreferences("reading_settings", Context.MODE_PRIVATE)
    fun sort(): LibrarySort = runCatching { LibrarySort.valueOf(preferences.getString("sort", "ADDED_NEWEST")!!) }.getOrDefault(LibrarySort.ADDED_NEWEST)
    fun global(): Boolean = preferences.getBoolean("remember_page", true)
    fun translation(id: String): String? = preferences.getString("translation_$id", null)
    fun setTranslation(id: String, language: String?) {
        preferences.edit().putString("translation_$id", language).apply()
    }
    fun overrides(): Map<String, ProgressMode> = preferences.all.mapNotNull { (key, value) ->
        if (!key.startsWith("book_")) null
        else runCatching { key.removePrefix("book_") to ProgressMode.valueOf(value as String) }.getOrNull()
    }.toMap()
    fun setSort(value: LibrarySort) { preferences.edit().putString("sort", value.name).apply() }
    fun setGlobal(value: Boolean) { preferences.edit().putBoolean("remember_page", value).apply() }
    fun setBook(id: String, value: ProgressMode) {
        preferences.edit().apply { if (value == ProgressMode.DEFAULT) remove("book_$id") else putString("book_$id", value.name) }.apply()
    }
}

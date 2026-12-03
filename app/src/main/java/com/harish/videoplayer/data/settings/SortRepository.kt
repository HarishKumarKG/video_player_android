package com.harish.videoplayer.data.settings

import android.content.Context
import com.harish.videoplayer.domain.model.VideoSortOrder
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Remembers the sort you picked (Date modified, Name, Longest, Largest…) on the phone,
 * so leaving a folder, closing the app or restarting the phone keeps the same order.
 */
@Singleton
class SortRepository @Inject constructor(
    @ApplicationContext context: Context
) {
    private val prefs = context.getSharedPreferences("sort", Context.MODE_PRIVATE)

    var videoSort: VideoSortOrder
        get() = VideoSortOrder.entries.firstOrNull { it.name == prefs.getString(KEY_VIDEO_SORT, null) }
            ?: VideoSortOrder.DATE_MODIFIED
        set(value) = prefs.edit().putString(KEY_VIDEO_SORT, value.name).apply()

    private companion object {
        const val KEY_VIDEO_SORT = "video_sort"
    }
}

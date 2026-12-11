package com.hongguo.watch.ui

/**
 * 库页内「收藏 / 历史 / 离线」分段切换策略。
 *
 * 点赞 / 预约 / 追更 云端未打通前不进分段（避免失败空页与转圈）。
 * 收藏、历史、离线由顶部分类按钮切换。
 *
 * 三列 / 列表是全局布局模式（设置 `library_layout_classic`），
 * 首页推荐/榜单/分类与库各分段共用；离线钻入分集时仍用列表。
 */
object LibrarySegmentPolicy {
    enum class Segment {
        FAVORITES,
        HISTORY,
        OFFLINE,
    }

    val ORDER: List<Segment> = listOf(
        Segment.FAVORITES,
        Segment.HISTORY,
        Segment.OFFLINE,
    )

    /**
     * 首页与库共用：是否用三列海报格。
     * [listMode] true=列表；false=三列（默认）。
     */
    fun usesPosterGrid(listMode: Boolean): Boolean = !listMode

    /**
     * 库分段是否用三列海报格。
     * [listMode] true=列表；false=三列（默认）。
     * 离线钻入分集时调用方应强制列表。
     */
    fun usesPosterGrid(segment: Segment, listMode: Boolean): Boolean {
        if (!usesPosterGrid(listMode)) return false
        return segment in ORDER
    }

}

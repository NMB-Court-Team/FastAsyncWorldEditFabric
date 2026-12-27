package net.astrorbits.fawe.async

/**
 * 后台编辑任务预计会改动的区域范围，仅用于提前抓取区段快照。
 *
 * 这个范围是估算值：命令可能使用变换、形状参数或跨区域移动，实际访问的方块不一定都在范围内。
 * 抓取快照时只要请求的区段不在范围内，就会退回小范围窗口抓取，因此范围偏差只影响性能，不影响正确性。
 *
 * @property minX 区域最小 X 坐标。
 * @property minY 区域最小 Y 坐标。
 * @property minZ 区域最小 Z 坐标。
 * @property maxX 区域最大 X 坐标。
 * @property maxY 区域最大 Y 坐标。
 * @property maxZ 区域最大 Z 坐标。
 */
internal data class JobBounds(
    val minX: Int,
    val minY: Int,
    val minZ: Int,
    val maxX: Int,
    val maxY: Int,
    val maxZ: Int,
) {
    /**
     * 判断区段是否落在预计范围内。
     *
     * @param sectionX 区段 X 坐标。
     * @param sectionY 区段 Y 坐标。
     * @param sectionZ 区段 Z 坐标。
     * @return 为 true 表示该区段在预计范围内。
     */
    fun containsSection(sectionX: Int, sectionY: Int, sectionZ: Int): Boolean {
        return sectionX in (minX shr 4)..(maxX shr 4) &&
            sectionY in (minY shr 4)..(maxY shr 4) &&
            sectionZ in (minZ shr 4)..(maxZ shr 4)
    }

    /**
     * 区段 Y 范围的下界。
     */
    val sectionMinY: Int get() = minY shr 4

    /**
     * 区段 Y 范围的上界。
     */
    val sectionMaxY: Int get() = maxY shr 4

    /**
     * 区段 X 范围的下界。
     */
    val sectionMinX: Int get() = minX shr 4

    /**
     * 区段 X 范围的上界。
     */
    val sectionMaxX: Int get() = maxX shr 4

    /**
     * 区段 Z 范围的下界。
     */
    val sectionMinZ: Int get() = minZ shr 4

    /**
     * 区段 Z 范围的上界。
     */
    val sectionMaxZ: Int get() = maxZ shr 4
}

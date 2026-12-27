package net.astrorbits.fawe.async

import com.sk89q.worldedit.EditSession
import com.sk89q.worldedit.coremc.internal.CoreMcWorld
import com.sk89q.worldedit.entity.BaseEntity
import com.sk89q.worldedit.entity.Entity
import com.sk89q.worldedit.extent.Extent
import com.sk89q.worldedit.fabric.internal.FabricWorldEdit
import com.sk89q.worldedit.math.BlockVector2
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.regions.Region
import com.sk89q.worldedit.util.Location
import com.sk89q.worldedit.util.SideEffect
import com.sk89q.worldedit.util.SideEffectSet
import com.sk89q.worldedit.world.RegenOptions
import com.sk89q.worldedit.world.World
import com.sk89q.worldedit.world.biome.BiomeType
import com.sk89q.worldedit.world.block.BaseBlock
import com.sk89q.worldedit.world.block.BlockState
import com.sk89q.worldedit.world.block.BlockStateHolder
import com.sk89q.worldedit.world.generation.ConfiguredFeatureType
import com.sk89q.worldedit.world.generation.StructureType
import com.sk89q.worldedit.world.weather.WeatherType
import net.astrorbits.fawe.config.FaweConfig
import net.astrorbits.fawe.guard.RegionEditGuards
import net.astrorbits.fawe.limit.FaweLimits
import net.astrorbits.fawe.queue.ChunkWriteQueue
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk

/**
 * 后台编辑任务看到的世界。
 *
 * 读取先查写入队列，再读按区段缓存的 [SectionSnapshot]。快照在服务器线程抓取，最多缓存
 * [MAX_SNAPSHOT_SECTIONS] 个区段。写入不直接改原版世界，而是查区域守卫后放进 [ChunkWriteQueue]，
 * 由每个 tick 的主线程提交；已经缓存过的区段快照会同步改成新状态。
 * 其他会触碰原版世界的方法都通过 [AsyncEditManager.callOnMain] 交回服务器线程执行。
 *
 * @param real 真实世界。
 * @param job 发起这次读取和写入的任务。
 */
internal class JobWorld(
    private val real: CoreMcWorld,
    private val job: AsyncEditJob,
) : World by real {
    private val snapshots = LinkedHashMap<Long, SectionSnapshot>()
    private var cachedBlockPosition = Long.MIN_VALUE
    private var cachedBlock: BaseBlock? = null
    private val adapter get() = FabricWorldEdit.getPlatform().adapter

    /**
     * 任务结束后在服务器线程清掉缓存的区段快照，避免历史里的编辑会话一直占着内存。
     */
    fun clearSnapshots() {
        snapshots.clear()
        cachedBlockPosition = Long.MIN_VALUE
        cachedBlock = null
    }

    override fun getBlock(position: BlockVector3): BlockState {
        job.checkCancelled()
        val x = position.x()
        val y = position.y()
        val z = position.z()
        ChunkWriteQueue.get(real, x, y, z)?.let { return it.toImmutableState() }
        return sectionFor(x, y, z).getState(x and 15, y and 15, z and 15)
    }

    override fun getFullBlock(position: BlockVector3): BaseBlock {
        job.checkCancelled()
        val x = position.x()
        val y = position.y()
        val z = position.z()
        val packed = BlockPos.asLong(x, y, z)
        cachedBlock?.let { if (cachedBlockPosition == packed) return it }
        val block = ChunkWriteQueue.get(real, x, y, z)
            ?: sectionFor(x, y, z).getFullBlock(x and 15, y and 15, z and 15)
        cachedBlockPosition = packed
        cachedBlock = block
        return block
    }

    override fun <T : BlockStateHolder<T>> setBlock(position: BlockVector3, block: T): Boolean =
        setBlockInternal(position, block)

    override fun <T : BlockStateHolder<T>> setBlock(
        position: BlockVector3,
        block: T,
        notifyAndLight: Boolean,
    ): Boolean = setBlockInternal(position, block)

    override fun <T : BlockStateHolder<T>> setBlock(
        position: BlockVector3,
        block: T,
        sideEffects: SideEffectSet,
    ): Boolean = setBlockInternal(position, block)

    override fun getBiome(position: BlockVector3): BiomeType {
        job.checkCancelled()
        val x = position.x()
        val y = position.y()
        val z = position.z()
        return sectionFor(x, y, z).getBiome(x and 15, y and 15, z and 15)
    }

    override fun getBiome(position: BlockVector2): BiomeType = getBiome(position.toBlockVector3())

    override fun setBiome(position: BlockVector3, biome: BiomeType): Boolean {
        job.checkCancelled()
        val ok = onMain { real.setBiome(position, biome) }
        if (ok) {
            val snap = snapshots[SectionPos.asLong(position.x() shr 4, position.y() shr 4, position.z() shr 4)]
            if (snap != null && snap !== SectionSnapshot.EMPTY) {
                snap.setBiome(position.x() and 15, position.y() and 15, position.z() and 15, biome)
            }
        }
        return ok
    }

    override fun setBiome(position: BlockVector2, biome: BiomeType): Boolean =
        setBiome(position.toBlockVector3(), biome)

    override fun getBlockLightLevel(position: BlockVector3): Int = onMain { real.getBlockLightLevel(position) }

    override fun applySideEffects(
        position: BlockVector3,
        previousType: BlockState,
        sideEffectSet: SideEffectSet,
    ): MutableSet<SideEffect> = onMain { real.applySideEffects(position, previousType, sideEffectSet) }

    override fun clearContainerBlockContents(position: BlockVector3): Boolean =
        onMain { real.clearContainerBlockContents(position) }

    override fun dropItem(position: Vector3, item: com.sk89q.worldedit.blocks.BaseItemStack) {
        onMain { real.dropItem(position, item) }
    }

    override fun canPlaceAt(position: BlockVector3, blockState: BlockState): Boolean =
        onMain { real.canPlaceAt(position, blockState) }

    override fun regenerate(region: Region, extent: Extent, options: RegenOptions): Boolean =
        onMain { real.regenerate(region, extent, options) }

    override fun generateTree(
        type: com.sk89q.worldedit.util.TreeGenerator.TreeType,
        editSession: EditSession,
        position: BlockVector3,
    ): Boolean = onMain { real.generateTree(type, editSession, position) }

    override fun generateStructure(
        type: StructureType,
        editSession: EditSession,
        position: BlockVector3,
    ): Boolean = onMain { real.generateStructure(type, editSession, position) }

    override fun generateFeature(
        type: ConfiguredFeatureType,
        editSession: EditSession,
        position: BlockVector3,
    ): Boolean = onMain { real.generateFeature(type, editSession, position) }

    override fun checkLoadedChunk(position: BlockVector3) {
    }

    override fun fixAfterFastMode(chunks: Iterable<BlockVector2>) {
        onMain { real.fixAfterFastMode(chunks) }
    }

    override fun sendBiomeUpdates(chunks: Iterable<BlockVector2>) {
        onMain { real.sendBiomeUpdates(chunks) }
    }

    override fun fixLighting(chunks: Iterable<BlockVector2>) {
        onMain { real.fixLighting(chunks) }
    }

    override fun playEffect(position: Vector3, type: Int, data: Int): Boolean =
        onMain { real.playEffect(position, type, data) }

    override fun getWeather(): WeatherType = onMain { real.weather }

    override fun getRemainingWeatherDuration(): Long = onMain { real.remainingWeatherDuration }

    override fun setWeather(weatherType: WeatherType) {
        onMain { real.setWeather(weatherType) }
    }

    override fun setWeather(weatherType: WeatherType, duration: Long) {
        onMain { real.setWeather(weatherType, duration) }
    }

    override fun isValid(): Boolean = onMain { real.isValid }

    override fun getMinY(): Int = job.minY

    override fun getMaxY(): Int = job.maxY

    override fun getMinimumPoint(): BlockVector3 = job.minimumPoint

    override fun getMaximumPoint(): BlockVector3 = job.maximumPoint

    override fun getEntities(): MutableList<out Entity> = onMain { real.entities }

    override fun getEntities(region: Region): MutableList<out Entity> = onMain { real.getEntities(region) }

    override fun createEntity(location: Location, entity: BaseEntity): Entity? =
        onMain { real.createEntity(location, entity) }

    private fun setBlockInternal(position: BlockVector3, block: BlockStateHolder<*>): Boolean {
        job.checkCancelled()
        val x = position.x()
        val y = position.y()
        val z = position.z()
        // 与当前方块相同就不必记历史、查区域守卫或排队写入。
        if (isSameBlock(getFullBlock(position), block)) {
            job.computed.incrementAndGet()
            return true
        }
        if (!RegionEditGuards.allows(real, x, y, z, job.actor)) {
            FaweLimits.recordFailure(job.actor)
            job.computed.incrementAndGet()
            return false
        }
        val captured = ChunkWriteQueue.capture(block)
        val next = captured.toImmutableState()
        snapshots[SectionPos.asLong(x shr 4, y shr 4, z shr 4)]?.let { snap ->
            if (snap !== SectionSnapshot.EMPTY) {
                snap.setBlock(x and 15, y and 15, z and 15, next, captured.nbt)
            }
        }
        ChunkWriteQueue.putCaptured(real, x, y, z, captured, job.actor, job)
        cachedBlockPosition = BlockPos.asLong(x, y, z)
        cachedBlock = captured
        job.computed.incrementAndGet()
        awaitQueueSpace()
        return true
    }

    /**
     * 判断当前方块和目标方块是否相同。
     *
     * 状态注册表里的方块状态是单例，同一状态且两边都没有 NBT 时直接按引用判等，避免逐属性比较。
     * 其余情况回退到 [BaseBlock.equals]，保持带 NBT 方块和不同状态对象的比较语义。
     *
     * @param current 当前位置的方块，可能带有 NBT。
     * @param target 准备写入的目标方块。
     * @return 两者相同时为 `true`。
     */
    private fun isSameBlock(current: BaseBlock, target: BlockStateHolder<*>): Boolean {
        val targetNbt = if (target is BaseBlock) target.nbt else null
        if (targetNbt == null && current.nbt == null &&
            current.toImmutableState() === target.toImmutableState()
        ) {
            return true
        }
        return current.equals(target)
    }

    private fun awaitQueueSpace() {
        val limit = FaweConfig.asyncChunkMemory
        if (limit <= 0) {
            return
        }
        if (AsyncEditManager.isOnServerThread()) {
            if (job.queued.get() >= limit) {
                ChunkWriteQueue.flush(real)
            }
            return
        }
        while (job.queued.get() >= limit) {
            job.checkCancelled()
            try {
                Thread.sleep(2)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AsyncEditCancelledException()
            }
        }
    }

    /**
     * 取一个区段的快照，缺失时在一次主线程任务里顺带抓取一批相邻区段。
     *
     * 预计范围内一次抓取当前 Y、Z 区段层上从当前 X 开始的多个 X 区段，与区域的方块遍历顺序一致；
     * 范围外退回当前区段周围的 3×3×3 小窗口。
     * 每批最多 [PREFETCH_SECTIONS] 个区段，避免单个主线程任务超时。
     *
     * @param x 方块的 X 坐标。
     * @param y 方块的 Y 坐标。
     * @param z 方块的 Z 坐标。
     * @return 对应区段的快照。
     */
    private fun sectionFor(x: Int, y: Int, z: Int): SectionSnapshot {
        job.checkCancelled()
        val sx = x shr 4
        val sy = y shr 4
        val sz = z shr 4
        val key = SectionPos.asLong(sx, sy, sz)
        snapshots[key]?.let { return it }
        val targets = prefetchTargets(sx, sy, sz)
        val captured = callOnMain { captureBatch(targets) }
        job.checkCancelled()
        for ((capturedKey, snapshot) in captured) {
            snapshots[capturedKey] = snapshot
        }
        while (snapshots.size > MAX_SNAPSHOT_SECTIONS) {
            val iterator = snapshots.entries.iterator()
            if (!iterator.hasNext()) {
                break
            }
            iterator.next()
            iterator.remove()
        }
        return snapshots[key] ?: callOnMain { captureBatch(listOf(Triple(sx, sy, sz))) }[key]
            ?: SectionSnapshot.EMPTY
    }

    /**
     * 计算一次抓取任务要覆盖的区段列表。
     *
     * @param sx 请求的区段 X 坐标。
     * @param sy 请求的区段 Y 坐标。
     * @param sz 请求的区段 Z 坐标。
     * @return 要抓取的区段坐标列表。
     */
    private fun prefetchTargets(sx: Int, sy: Int, sz: Int): List<Triple<Int, Int, Int>> {
        val bounds = job.bounds
        if (bounds != null && bounds.containsSection(sx, sy, sz)) {
            val startX = sx.coerceIn(bounds.sectionMinX, bounds.sectionMaxX)
            val endX = minOf(bounds.sectionMaxX, startX + PREFETCH_SECTIONS - 1)
            val targets = ArrayList<Triple<Int, Int, Int>>(endX - startX + 1)
            for (tx in startX..endX) {
                targets.add(Triple(tx, sy, sz))
            }
            return targets
        }
        val minSectionY = job.minY shr 4
        val maxSectionY = job.maxY shr 4
        val targets = ArrayList<Triple<Int, Int, Int>>(27)
        for (dx in -1..1) {
            for (dy in -1..1) {
                val ty = (sy + dy).coerceIn(minSectionY, maxSectionY)
                for (dz in -1..1) {
                    targets.add(Triple(sx + dx, ty, sz + dz))
                }
            }
        }
        return targets
    }

    /**
     * 在服务器线程抓取一批区段快照。
     *
     * @param targets 要抓取的区段坐标列表。
     * @return 以区段坐标为键的快照表。
     */
    private fun captureBatch(targets: List<Triple<Int, Int, Int>>): Map<Long, SectionSnapshot> {
        val result = HashMap<Long, SectionSnapshot>(targets.size * 2)
        val chunks = HashMap<Long, LevelChunk>()
        val queued = HashMap<Long, Map<Long, BaseBlock>>()
        for ((tx, ty, tz) in targets) {
            val chunkKey = ChunkPos.pack(tx, tz)
            val chunk = chunks[chunkKey] ?: real.world.getChunk(tx, tz).also { chunks[chunkKey] = it }
            val queuedBlocks = queued[chunkKey] ?: ChunkWriteQueue.queuedBlocks(real, tx, tz).also {
                queued[chunkKey] = it
            }
            result[SectionPos.asLong(tx, ty, tz)] = captureSection(chunk, queuedBlocks, tx, ty, tz)
        }
        return result
    }

    /**
     * 用原版区块和写入队列抓取一个区段的快照。
     *
     * @param chunk 区段所在的区块。
     * @param queued 该区块里等待写入的方块。
     * @param sx 区段 X 坐标。
     * @param sy 区段 Y 坐标。
     * @param sz 区段 Z 坐标。
     * @return 区段快照。
     */
    private fun captureSection(
        chunk: LevelChunk,
        queued: Map<Long, BaseBlock>,
        sx: Int,
        sy: Int,
        sz: Int,
    ): SectionSnapshot {
        val sectionIndex = chunk.getSectionIndex(sy shl 4)
        if (sectionIndex < 0 || sectionIndex >= chunk.sectionsCount) {
            return SectionSnapshot.EMPTY
        }
        val section = chunk.getSection(sectionIndex)
        val states = Array(4096) { index ->
            val lx = index and 15
            val lz = (index shr 4) and 15
            val ly = (index shr 8) and 15
            adapter.fromNativeBlockState(section.getBlockState(lx, ly, lz))
        }
        val blockEntities = HashMap<Int, BaseBlock>()
        val minX = sx shl 4
        val minY = sy shl 4
        val minZ = sz shl 4
        for (pos in chunk.blockEntities.keys) {
            if ((pos.x shr 4) == sx && (pos.y shr 4) == sy && (pos.z shr 4) == sz) {
                val full = real.getFullBlock(BlockVector3.at(pos.x, pos.y, pos.z))
                val index = ((pos.y and 15) shl 8) or ((pos.z and 15) shl 4) or (pos.x and 15)
                blockEntities[index] = full
            }
        }
        for ((packed, baseBlock) in queued) {
            val bx = net.minecraft.core.BlockPos.getX(packed)
            val by = net.minecraft.core.BlockPos.getY(packed)
            val bz = net.minecraft.core.BlockPos.getZ(packed)
            if ((by shr 4) != sy) {
                continue
            }
            val index = ((by and 15) shl 8) or ((bz and 15) shl 4) or (bx and 15)
            states[index] = baseBlock.toImmutableState()
            if (baseBlock.nbt != null) {
                blockEntities[index] = baseBlock
            } else {
                blockEntities.remove(index)
            }
        }
        val biomes = Array(64) { index ->
            val xb = index and 3
            val zb = (index shr 2) and 3
            val yb = (index shr 4) and 3
            val holder = chunk.getNoiseBiome((minX shr 2) + xb, (minY shr 2) + yb, (minZ shr 2) + zb)
            adapter.fromNativeBiome(holder.value())
        }
        return SectionSnapshot(states, blockEntities, biomes)
    }

    private fun <T> onMain(action: () -> T): T = AsyncEditManager.callOnMain(job, action)

    private fun <T> callOnMain(action: () -> T): T = AsyncEditManager.callOnMain(job, action)

    private companion object {
        const val MAX_SNAPSHOT_SECTIONS = 1024
        const val PREFETCH_SECTIONS = 64
    }
}

package net.astrorbits.fawe.queue

import com.sk89q.worldedit.coremc.internal.CoreMcWorld
import com.sk89q.worldedit.extension.platform.Actor
import com.sk89q.worldedit.internal.block.BlockStateIdAccess
import com.sk89q.worldedit.world.block.BaseBlock
import com.sk89q.worldedit.world.block.BlockStateHolder
import com.sk89q.worldedit.world.block.BlockState as WeBlockState
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.astrorbits.fawe.FastAsyncWorldEditMain
import net.astrorbits.fawe.config.FaweConfig
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import org.enginehub.linbus.tree.LinCompoundTag
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 按世界和区块暂存尚未写入的方块，并在服务器 tick 末尾按预算提交。
 *
 * 队列本身用锁保护，后台编辑线程可以同时把方块记进来，[get]、[put]、[flush] 和每个 tick 的取出不会互相破坏。
 * [put] 保存的是已经取到 NBT 的 [BaseBlock]。
 * tick 末尾取出的区块直接在服务器线程写入 [net.minecraft.world.level.chunk.LevelChunkSection]，每个 tick 受区块数、方块数和时间预算限制。
 * [flush] 在调用它的服务器线程上直接写入。
 *
 * 服务器停止回调在世界卸载前尝试写入队列里尚未落进区段的区块；被取消的后台任务先丢弃剩余的方块。
 * 某一区块写入失败时记入日志并跳过。
 */
object ChunkWriteQueue {
    private val lock = Any()
    private val worlds = HashMap<String, PendingWorld>()
    private var started = false
    private var generation = 0

    /**
     * 按配置里的并行度启动后台调度，并在每个服务器 tick 末尾取出区块。
     *
     * 已经启动时不再登记第二次回调。
     * 服务器停止时先让后台编辑放弃剩余方块，再尝试写入普通队列里尚未落进区段的区块。
     * 某一区块失败时记入日志并跳过。
     */
    fun start() {
        synchronized(lock) {
            if (started) {
                return
            }
            started = true
        }
        ServerTickEvents.END_SERVER_TICK.register { server -> drain(server) }
        ServerLifecycleEvents.SERVER_STOPPING.register { flushRemaining() }
    }

    /**
     * 读取尚未落盘的方块，包含已经取到的 NBT。正在提交的区块也算。
     *
     * @param world 方块所属世界，要与入队时的世界是同一个。
     * @param x 方块 X 坐标。
     * @param y 方块 Y 坐标。
     * @param z 方块 Z 坐标。
     * @return 队列里的方块；这个位置没有待写入变更时返回 null。
     */
    @JvmStatic
    fun get(world: CoreMcWorld, x: Int, y: Int, z: Int): BaseBlock? {
        val chunkKey = ChunkPos.pack(x shr 4, z shr 4)
        val packed = BlockPos.asLong(x, y, z)
        synchronized(lock) {
            val pending = worlds[world.id()] ?: return null
            pending.chunks[chunkKey]?.get(packed)?.let { return it.block }
            return pending.inFlight[chunkKey]?.get(packed)?.block
        }
    }

    /**
     * 把这个世界里还没交给服务器线程的区块立刻写入区段。
     *
     * 必须在服务器线程调用。生成实体前调用，避免实体在支撑方块写入前开始下落。
     *
     * @param world 要写回的世界，要与入队时的世界是同一个。
     */
    @JvmStatic
    fun flush(world: CoreMcWorld) {
        val batches = ArrayList<Triple<PendingWorld, Long, Long2ObjectOpenHashMap<PendingBlock>>>()
        synchronized(lock) {
            val pending = worlds[world.id()] ?: return
            for (chunkKey in pending.chunks.keys.toList()) {
                val blocks = pending.chunks.remove(chunkKey) ?: continue
                if (blocks.isEmpty()) {
                    continue
                }
                pending.inFlight[chunkKey] = blocks
                batches.add(Triple(pending, chunkKey, blocks))
            }
        }
        if (batches.isEmpty()) {
            return
        }
        for ((pending, chunkKey, blocks) in batches) {
            val snapshot = snapshot(pending.world, chunkKey, blocks)
            applyOrDrop(snapshot)
            synchronized(lock) { pending.inFlight.remove(chunkKey) }
        }
    }

    /**
     * 在服务器线程把方块收成 [BaseBlock]，并取走 NBT。
     *
     * 取 NBT 时可能读取入参里的方块实体标签。没有 NBT 时返回不带标签的方块。
     * 有 NBT 时，返回的方块持有已经算完的标签，不再使用入参里的 [com.sk89q.worldedit.util.concurrency.LazyReference]。
     *
     * @param block 要收下的方块。可以只有状态，也可以带方块实体标签。
     * @return NBT 已经取到的方块。没有标签时 NBT 为空。
     */
    fun capture(block: BlockStateHolder<*>): BaseBlock {
        val snapshot = block.toBaseBlock()
        val nbt = snapshot.nbt ?: return snapshot
        return snapshot.toImmutableState().toBaseBlock(nbt)
    }

    /**
     * 记下一次方块变更，替换同一位置上还没提交的方块。
     *
     * @param world 方块所属世界。
     * @param x 方块 X 坐标。
     * @param y 方块 Y 坐标。
     * @param z 方块 Z 坐标。
     * @param block 要写入的方块。NBT 在这次调用里取走。
     * @param actor 写入时用来再次询问 [net.astrorbits.fawe.guard.RegionEditGuards] 的对象。没有行为主体时为 null。
     */
    fun put(world: CoreMcWorld, x: Int, y: Int, z: Int, block: BlockStateHolder<*>, actor: Actor?) {
        put(world, x, y, z, block, actor, null)
    }

    /**
     * 记下一次方块变更，并登记写入结果回调。
     *
     * @return 方块所在区块队列里的待写入方块数。
     */
    internal fun put(
        world: CoreMcWorld,
        x: Int,
        y: Int,
        z: Int,
        block: BlockStateHolder<*>,
        actor: Actor?,
        listener: BlockApplyListener?,
    ): Int = putCaptured(world, x, y, z, capture(block), actor, listener)

    /**
     * 记下已经取好 NBT 的方块变更，并登记写入结果回调，避免重复转换方块状态。
     */
    internal fun putCaptured(
        world: CoreMcWorld,
        x: Int,
        y: Int,
        z: Int,
        captured: BaseBlock,
        actor: Actor?,
        listener: BlockApplyListener?,
    ): Int {
        val chunkKey = ChunkPos.pack(x shr 4, z shr 4)
        val packed = BlockPos.asLong(x, y, z)
        synchronized(lock) {
            val pending = worlds.getOrPut(world.id()) { PendingWorld(world) }
            pending.world = world
            val blocks = pending.chunks.getOrPut(chunkKey) { Long2ObjectOpenHashMap() }
            val previous = blocks.put(packed, PendingBlock(captured, actor, listener))
            if (previous != null) {
                previous.complete(false, x, y, z)
            }
            listener?.onBlockQueued()
            var size = blocks.size
            val inFlight = pending.inFlight[chunkKey]
            if (inFlight != null) {
                size += inFlight.size
            }
            return size
        }
    }

    /**
     * 查询一个区块里所有待写入的方块，包含正在提交的区块，键是 [BlockPos.asLong] 坐标。
     */
    internal fun queuedBlocks(world: CoreMcWorld, chunkX: Int, chunkZ: Int): Map<Long, BaseBlock> {
        val chunkKey = ChunkPos.pack(chunkX, chunkZ)
        val result = HashMap<Long, BaseBlock>()
        synchronized(lock) {
            val pending = worlds[world.id()] ?: return result
            val inFlight = pending.inFlight[chunkKey]
            if (inFlight != null) {
                for (entry in inFlight.long2ObjectEntrySet()) {
                    result[entry.longKey] = entry.value.block
                }
            }
            val chunks = pending.chunks[chunkKey]
            if (chunks != null) {
                for (entry in chunks.long2ObjectEntrySet()) {
                    result[entry.longKey] = entry.value.block
                }
            }
        }
        return result
    }

    /**
     * 查询一个区块里所有待写入的方块数，包含正在提交的区块。
     */
    internal fun queuedInChunk(world: CoreMcWorld, x: Int, z: Int): Int {
        val chunkKey = ChunkPos.pack(x shr 4, z shr 4)
        synchronized(lock) {
            val pending = worlds[world.id()] ?: return 0
            return (pending.chunks[chunkKey]?.size ?: 0) + (pending.inFlight[chunkKey]?.size ?: 0)
        }
    }

    /**
     * 丢弃某个监听器还没写进世界的方块。可以在服务器线程调用。
     */
    fun dropQueued(listener: BlockApplyListener) {
        val dropped = ArrayList<PendingBlock>()
        synchronized(lock) {
            for (pending in worlds.values) {
                for (blocks in pending.chunks.values) {
                    val iterator = blocks.long2ObjectEntrySet().iterator()
                    while (iterator.hasNext()) {
                        val entry = iterator.next()
                        if (entry.value.listener === listener) {
                            dropped.add(entry.value)
                            iterator.remove()
                        }
                    }
                }
                for (blocks in pending.inFlight.values) {
                    val iterator = blocks.long2ObjectEntrySet().iterator()
                    while (iterator.hasNext()) {
                        val entry = iterator.next()
                        if (entry.value.listener === listener) {
                            dropped.add(entry.value)
                            iterator.remove()
                        }
                    }
                }
            }
        }
        for (block in dropped) {
            block.complete(false, 0, 0, 0)
        }
    }

    private fun drain(server: MinecraftServer) {
        val maxChunks = FaweConfig.chunksPerTick
        val maxBlocks = FaweConfig.asyncTickBudget
        val deadline = System.nanoTime() + FaweConfig.asyncTickBudgetMillis * 1_000_000L
        var takenChunks = 0
        var takenBlocks = 0
        while (takenChunks < maxChunks &&
            (takenChunks == 0 || (takenBlocks < maxBlocks && System.nanoTime() < deadline))
        ) {
            val next = takeNextChunk() ?: break
            val (pending, chunkKey, blocks) = next
            val snapshot = snapshot(pending.world, chunkKey, blocks)
            applyOrDrop(snapshot)
            takenBlocks += blocks.size
            takenChunks++
            synchronized(lock) { pending.inFlight.remove(chunkKey) }
        }
    }

    private fun takeNextChunk(): Triple<PendingWorld, Long, Long2ObjectOpenHashMap<PendingBlock>>? {
        synchronized(lock) {
            for (pending in worlds.values) {
                val iterator = pending.chunks.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    iterator.remove()
                    if (entry.value.isEmpty()) {
                        continue
                    }
                    pending.inFlight[entry.key] = entry.value
                    return Triple(pending, entry.key, entry.value)
                }
            }
        }
        return null
    }

    private fun applyOrDrop(snapshot: ChunkSnapshot) {
        try {
            FabricSectionApplier.apply(snapshot, prepare(snapshot))
        } catch (throwable: Throwable) {
            FastAsyncWorldEditMain.LOGGER.error(
                "Failed to apply chunk {}, {} in {}",
                snapshot.chunkX,
                snapshot.chunkZ,
                snapshot.world.id(),
                throwable,
            )
            dropSnapshot(snapshot)
        }
    }

    private fun dropSnapshot(snapshot: ChunkSnapshot) {
        for (change in snapshot.changes) {
            change.pending?.complete(false, change.x, change.y, change.z)
        }
    }

    /**
     * 在服务器停止、世界仍可写入时，尝试把还没落进区段的区块直接写完。
     */
    private fun flushRemaining() {
        val pendingWorlds: List<Pair<String, PendingWorld>>
        synchronized(lock) {
            generation++
            pendingWorlds = worlds.entries.map { it.key to it.value }
            worlds.clear()
        }
        for ((_, pending) in pendingWorlds) {
            val chunkKeys = HashSet<Long>()
            synchronized(lock) {
                chunkKeys.addAll(pending.chunks.keys)
                chunkKeys.addAll(pending.inFlight.keys)
            }
            for (chunkKey in chunkKeys) {
                val blocks = synchronized(lock) {
                    merge(pending.inFlight.remove(chunkKey), pending.chunks.remove(chunkKey))
                } ?: continue
                if (blocks.isEmpty()) {
                    continue
                }
                val chunkSnapshot = snapshot(pending.world, chunkKey, blocks)
                try {
                    FabricSectionApplier.apply(chunkSnapshot, prepare(chunkSnapshot))
                } catch (throwable: Throwable) {
                    FastAsyncWorldEditMain.LOGGER.error(
                        "Failed to apply chunk {}, {} in {} while the server was stopping",
                        chunkSnapshot.chunkX,
                        chunkSnapshot.chunkZ,
                        pending.world.id(),
                        throwable,
                    )
                    dropSnapshot(chunkSnapshot)
                }
            }
        }
    }

    private fun merge(
        older: Long2ObjectOpenHashMap<PendingBlock>?,
        newer: Long2ObjectOpenHashMap<PendingBlock>?,
    ): Long2ObjectOpenHashMap<PendingBlock>? {
        if (older == null) {
            return newer
        }
        if (newer == null) {
            return older
        }
        val iterator = newer.long2ObjectEntrySet().iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val replaced = older.put(entry.longKey, entry.value)
            if (replaced != null) {
                replaced.complete(false, BlockPos.getX(entry.longKey), BlockPos.getY(entry.longKey), BlockPos.getZ(entry.longKey))
            }
        }
        return older
    }

    private fun snapshot(world: CoreMcWorld, chunkKey: Long, blocks: Long2ObjectOpenHashMap<PendingBlock>): ChunkSnapshot {
        val changes = ArrayList<QueuedChange>(blocks.size)
        val iterator = blocks.long2ObjectEntrySet().iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val packed = entry.longKey
            val block = entry.value
            changes.add(
                QueuedChange(
                    x = BlockPos.getX(packed),
                    y = BlockPos.getY(packed),
                    z = BlockPos.getZ(packed),
                    state = block.block.toImmutableState(),
                    nbt = block.block.nbt,
                    actor = block.actor,
                    pending = block,
                ),
            )
        }
        return ChunkSnapshot(
            world = world,
            chunkX = ChunkPos.getX(chunkKey),
            chunkZ = ChunkPos.getZ(chunkKey),
            changes = changes,
        )
    }

    private fun prepare(snapshot: ChunkSnapshot): List<PreparedChange> {
        val prepared = ArrayList<PreparedChange>(snapshot.changes.size)
        for (change in snapshot.changes) {
            val id = BlockStateIdAccess.getBlockStateId(change.state)
            val vanilla = if (BlockStateIdAccess.isValidInternalId(id)) Block.stateById(id) else null
            prepared.add(
                PreparedChange(
                    x = change.x,
                    y = change.y,
                    z = change.z,
                    vanilla = vanilla,
                    fallback = change.state,
                    nbt = change.nbt,
                    actor = change.actor,
                    pending = change.pending,
                ),
            )
        }
        return prepared
    }

    private class PendingWorld(var world: CoreMcWorld) {
        val chunks = HashMap<Long, Long2ObjectOpenHashMap<PendingBlock>>()
        val inFlight = HashMap<Long, Long2ObjectOpenHashMap<PendingBlock>>()
    }
}

internal class PendingBlock(
    val block: BaseBlock,
    val actor: Actor?,
    val listener: BlockApplyListener?,
) {
    private val done = AtomicBoolean(false)

    fun isDone(): Boolean = done.get()

    /**
     * 给这个方块收尾。每个方块只生效一次。
     *
     * @param applied 为 true 表示已经写进世界，为 false 表示被跳过或丢弃。
     */
    fun complete(applied: Boolean, x: Int, y: Int, z: Int) {
        if (!done.compareAndSet(false, true)) {
            return
        }
        val callback = listener ?: return
        if (applied) {
            callback.onBlockApplied()
        } else {
            callback.onBlockDropped()
        }
    }
}

internal class ChunkSnapshot(
    val world: CoreMcWorld,
    val chunkX: Int,
    val chunkZ: Int,
    val changes: List<QueuedChange>,
)

internal class QueuedChange(
    val x: Int,
    val y: Int,
    val z: Int,
    val state: WeBlockState,
    val nbt: LinCompoundTag?,
    val actor: Actor?,
    val pending: PendingBlock?,
)

internal class PreparedChange(
    val x: Int,
    val y: Int,
    val z: Int,
    val vanilla: net.minecraft.world.level.block.state.BlockState?,
    val fallback: WeBlockState,
    val nbt: LinCompoundTag?,
    val actor: Actor?,
    val pending: PendingBlock?,
)

package net.astrorbits.fawe.queue

import com.sk89q.worldedit.coremc.internal.CoreMcWorld
import com.sk89q.worldedit.entity.BaseEntity
import com.sk89q.worldedit.entity.Entity
import com.sk89q.worldedit.extension.platform.Actor
import com.sk89q.worldedit.extent.AbstractDelegateExtent
import com.sk89q.worldedit.extent.Extent
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.regions.Region
import com.sk89q.worldedit.util.Location
import com.sk89q.worldedit.world.World
import com.sk89q.worldedit.world.block.BaseBlock
import com.sk89q.worldedit.world.block.BlockStateHolder
import net.astrorbits.fawe.guard.RegionEditGuards
import net.astrorbits.fawe.limit.FaweLimits

/**
 * 把方块变更按区块收进 [ChunkWriteQueue]，不把每个方块直接交给世界。
 *
 * 挂在磁盘历史内侧。历史先记下旧方块，再由队列写入。`//undo` 重放走 `bypassHistory`，仍然经过这一层。
 * [getFullBlock] 在这个坐标有待写入或正在提交的记录时，返回队列里的方块。那份方块有标签时带 NBT，没有时 NBT 为空。[getBlock] 只返回方块状态。
 * 新方块没有 NBT 时，状态与当前位置相同则不入队。有 NBT 时，状态和标签都相同才不入队。
 * 非 [CoreMcWorld] 的范围原样交给内层。区域守卫拒绝时方块不入队。`maxFails` 小于 0 时不抛出并返回 false；只有 `maxFails` 大于等于 0 且本次拒绝次数大于它时才抛出 [net.astrorbits.fawe.limit.FaweLimitException]。
 *
 * 实体的增删同样询问区域守卫，不看 [world] 的类型。[createEntity] 按生成位置询问，被拒绝时不生成并返回 null。
 * [getEntities] 返回的实体和 [createEntity] 的返回值都包成 [GuardedEntity]：调用它的 `remove()` 时按实体所在位置询问，被拒绝时不删除并返回 false。
 * 两种拒绝都调用 [FaweLimits.recordFailure]。
 *
 * @param extent ChangeSet 内侧的下一层范围。
 * @param world 这次会话正在编辑的世界。
 * @param actor 发起编辑的对象。没有行为主体时为 null。控制台是非空的 [Actor]。
 */
class QueuedExtent(
    extent: Extent,
    private val world: World,
    private val actor: Actor?,
) : AbstractDelegateExtent(extent) {

    override fun getFullBlock(position: BlockVector3): BaseBlock {
        val queued = queuedBlock(position)
        if (queued != null) {
            return queued
        }
        return super.getFullBlock(position)
    }

    override fun <T : BlockStateHolder<T>> setBlock(location: BlockVector3, block: T): Boolean {
        val levelWorld = world as? CoreMcWorld ?: return super.setBlock(location, block)
        if (!RegionEditGuards.allows(world, location.x(), location.y(), location.z(), actor)) {
            FaweLimits.recordFailure(actor)
            return false
        }
        val captured = ChunkWriteQueue.capture(block)
        val next = captured.toImmutableState()
        val current = getBlock(location)
        if (current == next && keepsSameTile(captured, location)) {
            return false
        }
        ChunkWriteQueue.put(levelWorld, location.x(), location.y(), location.z(), captured, actor)
        return true
    }

    override fun getBlock(position: BlockVector3): com.sk89q.worldedit.world.block.BlockState {
        val queued = queuedBlock(position)
        if (queued != null) {
            return queued.toImmutableState()
        }
        return super.getBlock(position)
    }

    override fun getEntities(): MutableList<out Entity> = guardEntities(super.getEntities())

    override fun getEntities(region: Region): MutableList<out Entity> = guardEntities(super.getEntities(region))

    override fun createEntity(location: Location, entity: BaseEntity): Entity? {
        if (!allowsAt(location)) {
            FaweLimits.recordFailure(actor)
            return null
        }
        return super.createEntity(location, entity)?.let(::GuardedEntity)
    }

    /**
     * 新方块没有 NBT 时返回 true。有 NBT 时，与 [getFullBlock] 读到的标签相同才返回 true。
     *
     * 调用前方块状态已经相同。状态不同的变更不会进入这里。
     */
    private fun keepsSameTile(captured: BaseBlock, location: BlockVector3): Boolean {
        val nbt = captured.nbt ?: return true
        return nbt == getFullBlock(location).nbt
    }

    private fun queuedBlock(position: BlockVector3): BaseBlock? {
        val levelWorld = world as? CoreMcWorld ?: return null
        return ChunkWriteQueue.get(levelWorld, position.x(), position.y(), position.z())
    }

    /**
     * 按位置所在的方块询问区域守卫。
     *
     * @param location 实体生成或删除前所在的位置。
     * @return 每一个守卫实现都允许时返回 true。
     */
    private fun allowsAt(location: Location): Boolean =
        RegionEditGuards.allows(world, location.blockX, location.blockY, location.blockZ, actor)

    private fun guardEntities(entities: List<Entity>): MutableList<out Entity> =
        entities.mapTo(ArrayList(entities.size)) { GuardedEntity(it) }

    /**
     * 交给调用方的实体，删除前按所在位置询问区域守卫。其余行为与原实体相同。
     *
     * @param entity 内层范围给出的实体。
     */
    private inner class GuardedEntity(private val entity: Entity) : Entity by entity {
        override fun remove(): Boolean {
            if (!allowsAt(entity.location)) {
                FaweLimits.recordFailure(actor)
                return false
            }
            return entity.remove()
        }
    }
}

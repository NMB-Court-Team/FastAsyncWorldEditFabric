package net.astrorbits.fawe.queue

import net.astrorbits.fawe.FastAsyncWorldEditMain
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 方块写进世界之后的回调。
 *
 * [FabricSectionApplier] 在服务器线程上把一个区块的变更写进区段后，对每个方块状态真的变了的位置调用已登记的回调。
 * 只载入 NBT、方块状态没变的变更不通知。
 * 别的模组用它补上自己挂在 `Level.setBlock` 上的逻辑，例如回放记录。
 * 回调抛出的异常只记日志，不影响同一批里的其余坐标和其余回调。
 */
fun interface BlockWriteListener {
    /**
     * @param level 写入的世界。
     * @param pos 写入的坐标。
     * @param state 写入后的方块状态。
     */
    fun onBlockWritten(level: ServerLevel, pos: BlockPos, state: BlockState)
}

/**
 * 已登记的 [BlockWriteListener]。
 */
object BlockWriteListeners {
    private val listeners = CopyOnWriteArrayList<BlockWriteListener>()

    /**
     * 登记回调。后登记的同样会收到通知。重复登记同一个实例会通知多次。
     *
     * @param listener 方块写进世界之后调用的回调。
     */
    @JvmStatic
    fun register(listener: BlockWriteListener) {
        listeners.add(listener)
    }

    /**
     * @return 已登记回调的数量。为 0 时 [fire] 直接返回。
     */
    @JvmStatic
    fun size(): Int = listeners.size

    /**
     * 通知全部回调。服务器线程调用。
     *
     * @param level 写入的世界。
     * @param x 方块世界坐标 X。
     * @param y 方块世界坐标 Y。
     * @param z 方块世界坐标 Z。
     * @param state 写入后的方块状态。
     */
    @JvmStatic
    fun fire(level: ServerLevel, x: Int, y: Int, z: Int, state: BlockState) {
        if (listeners.isEmpty()) {
            return
        }
        val pos = BlockPos(x, y, z)
        for (listener in listeners) {
            try {
                listener.onBlockWritten(level, pos, state)
            } catch (throwable: Throwable) {
                FastAsyncWorldEditMain.LOGGER.error("Block write listener failed.", throwable)
            }
        }
    }
}

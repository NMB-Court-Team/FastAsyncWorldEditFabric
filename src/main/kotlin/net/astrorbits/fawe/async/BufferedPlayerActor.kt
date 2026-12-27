package net.astrorbits.fawe.async

import com.sk89q.worldedit.entity.Player
import com.sk89q.worldedit.util.formatting.text.Component

/**
 * 暂存命令输出消息的玩家主体包装。
 *
 * 后台命令在方块尚未全部提交时就会结束，命令自身打印的“操作成功”等消息如果直接发送，会出现在
 * 后台完成消息之前。这个包装把打印调用按顺序记下来，由 [flush] 在实际完成后统一交给原主体；
 * [discard] 用于任务取消时丢弃这些消息。其余玩家接口全部委托给原主体。
 *
 * @param delegate 实际负责输出消息的玩家主体。
 */
@Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
internal class BufferedPlayerActor(
    private val delegate: Player,
) : Player by delegate {
    private val lock = Any()
    private val pending = ArrayList<() -> Unit>()
    private var buffering = true

    /**
     * 打印原始消息，缓冲期间只记录打印动作。
     *
     * @param msg 要打印的原始消息。
     */
    override fun printRaw(msg: String) {
        buffer { delegate.printRaw(msg) }
    }

    /**
     * 打印调试消息，缓冲期间只记录打印动作。
     *
     * @param msg 要打印的调试消息。
     */
    override fun printDebug(msg: String) {
        buffer { delegate.printDebug(msg) }
    }

    /**
     * 打印普通消息，缓冲期间只记录打印动作。
     *
     * @param msg 要打印的普通消息。
     */
    override fun print(msg: String) {
        buffer { delegate.print(msg) }
    }

    /**
     * 打印错误消息，缓冲期间只记录打印动作。
     *
     * @param msg 要打印的错误消息。
     */
    override fun printError(msg: String) {
        buffer { delegate.printError(msg) }
    }

    /**
     * 打印组件消息，缓冲期间只记录打印动作。
     *
     * @param component 要打印的组件消息。
     */
    override fun print(component: Component) {
        buffer { delegate.print(component) }
    }

    /**
     * 按记录顺序把暂存的消息输出到原主体。
     */
    fun flush() {
        val actions = synchronized(lock) {
            buffering = false
            val copy = pending.toList()
            pending.clear()
            copy
        }
        for (action in actions) {
            action()
        }
    }

    /**
     * 丢弃暂存的消息，之后的打印直接交给原主体。
     */
    fun discard() {
        synchronized(lock) {
            buffering = false
            pending.clear()
        }
    }

    private fun buffer(action: () -> Unit) {
        synchronized(lock) {
            if (buffering) {
                pending.add(action)
                return
            }
        }
        action()
    }
}

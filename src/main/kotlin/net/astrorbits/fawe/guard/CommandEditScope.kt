package net.astrorbits.fawe.guard

import com.sk89q.worldedit.extension.platform.Actor
import net.astrorbits.fawe.FastAsyncWorldEditMain
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 一次 WorldEdit 命令执行期间的线程作用域。
 *
 * [begin] 与 [end] 必须在同一条线程上成对调用。[end] 在编辑会话已经关闭之后调用。
 * 最外层的 [end] 先通知监听，再把该线程标记为不在命令中。内层的 [end] 只减少嵌套层数。
 * 笔刷和其它直接创建编辑会话的路径不进入这个作用域。
 */
object CommandEditScope {
    private val listeners = CopyOnWriteArrayList<CommandEditListener>()
    private val depth = ThreadLocal.withInitial { 0 }

    /**
     * 当前线程是否正处在某次 WorldEdit 命令的作用域里，含最外层 [end] 通知监听的那一段。
     */
    @JvmStatic
    fun isActive(): Boolean = depth.get() > 0

    /**
     * 登记命令结束时的监听。后登记的同样会收到通知。重复登记同一个实例会通知多次。
     *
     * @param listener 在最外层 [end] 里、作用域尚未清除时调用。
     */
    @JvmStatic
    fun register(listener: CommandEditListener) {
        listeners.add(listener)
    }

    /**
     * 开始一层命令作用域。最外层从零开始。
     */
    @JvmStatic
    fun begin() {
        depth.set(depth.get() + 1)
    }

    /**
     * 结束一层命令作用域。
     *
     * 最外层先逐个调用监听，某个监听抛出的异常只记入日志，然后才清除作用域。
     * 没有匹配的 [begin] 时直接返回。
     *
     * @param actor 这条命令的执行者。
     */
    @JvmStatic
    fun end(actor: Actor) {
        val current = depth.get()
        if (current <= 0) {
            depth.set(0)
            return
        }
        if (current > 1) {
            depth.set(current - 1)
            return
        }
        try {
            for (listener in listeners) {
                try {
                    listener.onCommandFinished(actor)
                } catch (throwable: Throwable) {
                    FastAsyncWorldEditMain.LOGGER.error("Command edit listener failed.", throwable)
                }
            }
        } finally {
            depth.set(0)
        }
    }
}

/**
 * WorldEdit 命令的编辑会话关闭之后的回调。
 */
fun interface CommandEditListener {
    /**
     * 这条命令的编辑会话已经关闭，命令作用域尚未清除。
     *
     * @param actor 这条命令的执行者。控制台不是玩家。
     */
    fun onCommandFinished(actor: Actor)
}

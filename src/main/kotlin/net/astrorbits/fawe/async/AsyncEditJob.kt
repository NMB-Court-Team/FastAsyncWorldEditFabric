package net.astrorbits.fawe.async

import com.sk89q.worldedit.EditSession
import com.sk89q.worldedit.LocalSession
import com.sk89q.worldedit.coremc.internal.CoreMcWorld
import com.sk89q.worldedit.entity.Player
import com.sk89q.worldedit.extension.platform.Actor
import com.sk89q.worldedit.math.BlockVector3
import net.astrorbits.fawe.config.FaweConfig
import net.astrorbits.fawe.queue.BlockApplyListener
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 一次在后台线程执行、按 tick 分批写入的编辑任务。
 *
 * 任务持有原始行为主体、代理主体、会话和参数，后台线程通过线程本地变量 [getCurrent] 把自己暴露给
 * [LocalSession] 和事件监听器：新建编辑会话时用 [world] 替代真实世界，并关闭历史记录追踪。
 * 方块写入结果通过 [BlockApplyListener] 回调累计到任务计数里，用于进度显示和等待全部提交完成。
 */
internal class AsyncEditJob(
    val actor: Actor,
    val proxyActor: Actor,
    val session: LocalSession,
    val rawArguments: String,
    val splitArgs: Array<String>,
    val realWorld: CoreMcWorld,
    val estimate: Long,
    val bounds: JobBounds? = null,
) : BlockApplyListener {
    val id: UUID = UUID.randomUUID()
    val ownerId: UUID = actor.uniqueId

    /**
     * 后台命令执行时注入的命令主体。玩家代理会被 [BufferedPlayerActor] 包装，命令自己的提示先暂存，
     * 等全部方块提交后再统一输出，避免“操作成功”出现在后台完成之前。
     */
    val commandActor: Actor = if (proxyActor is Player) BufferedPlayerActor(proxyActor) else proxyActor

    /**
     * 预计影响的方块数超过历史阈值时为 true。这时不创建磁盘历史和撤销记录。
     */
    val isHistoryDisabled: Boolean =
        FaweConfig.asyncHistoryMaxBlocks <= 0L || estimate > FaweConfig.asyncHistoryMaxBlocks

    val minY: Int = realWorld.minY
    val maxY: Int = realWorld.maxY
    val minimumPoint: BlockVector3 = BlockVector3.at(-30_000_000, minY, -30_000_000)
    val maximumPoint: BlockVector3 = BlockVector3.at(30_000_000, maxY, 30_000_000)

    /**
     * 这个任务看到的世界。首次读取时创建，后台线程只通过它读写世界。
     */
    val world: JobWorld by lazy { JobWorld(realWorld, this) }

    @Volatile
    var cancelled: Boolean = false

    @Volatile
    var failed: Boolean = false

    @Volatile
    var finished: Boolean = false

    @Volatile
    var editSession: EditSession? = null

    val computed = AtomicLong(0L)
    val applied = AtomicLong(0L)
    val dropped = AtomicLong(0L)
    val queued = AtomicInteger(0)

    /**
     * 上一次进度消息里显示的已处理方块数，只在服务器线程上读写。
     */
    var lastProgressPrinted: Long = 0L

    override fun onBlockQueued() {
        queued.incrementAndGet()
    }

    override fun onBlockApplied() {
        applied.incrementAndGet()
        queued.decrementAndGet()
    }

    override fun onBlockDropped() {
        dropped.incrementAndGet()
        queued.decrementAndGet()
    }

    override fun isCancelled(): Boolean = cancelled

    fun checkCancelled() {
        if (cancelled) {
            throw AsyncEditCancelledException()
        }
    }

    fun attachEditSession(session: EditSession) {
        editSession = session
    }

    fun processed(): Long = applied.get() + dropped.get()

    fun cancel() {
        cancelled = true
    }

    /**
     * 把命令执行期间暂存的输出消息交给真实玩家主体。
     */
    fun flushCommandMessages() {
        (commandActor as? BufferedPlayerActor)?.flush()
    }

    /**
     * 丢弃命令执行期间暂存的输出消息，用于任务被取消的场景。
     */
    fun discardCommandMessages() {
        (commandActor as? BufferedPlayerActor)?.discard()
    }

    companion object {
        private val CURRENT = ThreadLocal<AsyncEditJob?>()

        /**
         * 当前线程正在执行的后台任务；普通服务器线程或非后台编辑时为 null。
         */
        @JvmStatic
        fun getCurrent(): AsyncEditJob? = CURRENT.get()

        internal fun setCurrent(job: AsyncEditJob?) {
            if (job == null) {
                CURRENT.remove()
            } else {
                CURRENT.set(job)
            }
        }
    }
}

/**
 * 后台任务被取消时由读取、写入或等待队列空间处抛出，用来尽快结束命令执行。
 */
internal class AsyncEditCancelledException : RuntimeException("Async edit cancelled")

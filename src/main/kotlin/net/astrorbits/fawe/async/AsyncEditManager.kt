package net.astrorbits.fawe.async

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.coremc.internal.CoreMcWorld
import com.sk89q.worldedit.event.platform.CommandEvent
import com.sk89q.worldedit.extension.platform.Actor
import com.sk89q.worldedit.extension.platform.Locatable
import com.sk89q.worldedit.extension.platform.PlatformCommandManager
import com.sk89q.worldedit.session.request.Request
import com.sk89q.worldedit.util.formatting.text.TextComponent
import com.sk89q.worldedit.util.formatting.text.TranslatableComponent
import net.astrorbits.fawe.FastAsyncWorldEditMain
import net.astrorbits.fawe.config.FaweConfig
import net.astrorbits.fawe.queue.ChunkWriteQueue
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.server.MinecraftServer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 后台编辑任务的调度中心。
 *
 * 玩家执行大规模写入命令时，[tryDispatch] 在服务器线程检查命令种类、是否忙碌和预计方块数，
 * 再把命令交给后台线程池执行。命令里的世界读写通过 [JobWorld] 访问缓存快照和写入队列，
 * 不能直接在后台线程进行的操作和区段快照抓取则排进主线程任务表，在服务器 tick 末尾用
 * [FaweConfig.asyncTickBudgetMillis] 的时间预算处理。后台命令结束后，任务回到主线程记住历史、
 * 刷新方块背包并发送完成消息。
 *
 * 同一名玩家同一时间只允许一个后台编辑任务。服务器停止时取消所有任务并丢弃尚未提交的方块。
 */
object AsyncEditManager {
    private val lock = Any()
    private val busy = HashMap<UUID, AsyncEditJob>()
    private val mainTasks = ArrayDeque<MainTask>()

    @Volatile
    private var server: MinecraftServer? = null

    private var executor: ExecutorService? = null
    private var started = false
    private var tickCounter = 0L

    private val ASYNC_WRITE_COMMANDS = setOf(
        "/set", "/replace", "/re", "/rep", "/overlay", "/naturalize", "/walls", "/faces", "/outline",
        "/smooth", "/snowsmooth",
        "/move", "/stack", "/regen", "/deform", "/hollow", "/forest", "/flora", "/update", "/center",
        "/middle",
        "/line", "/curve", "/paste", "/cut", "/setbiome", "/replacebiome",
        "/sphere", "/hsphere", "/cyl", "/hcyl", "/cone", "/pyramid", "/hpyramid",
        "/feature", "/structure", "/generate", "/gen", "/g", "/generatebiome", "/genbiome", "/gb",
        "/fill", "/fillr", "/drain",
        "fixlava", "/fixlava", "fixwater", "/fixwater", "removeabove", "/removeabove",
        "removebelow", "/removebelow", "removenear", "/removenear", "replacenear", "/replacenear",
        "snow", "/snow", "thaw", "/thaw", "green", "/green", "extinguish", "/ex", "/ext", "/extinguish",
        "ex", "ext", "butcher", "remove", "rem", "rement", "forestgen", "pumpkins",
        "undo", "/undo", "redo", "/redo",
    )

    /**
     * 启动后台线程池，并登记主线程任务处理和服务器停止回调。重复调用不会再登记。
     */
    @JvmStatic
    fun start() {
        synchronized(lock) {
            if (started) {
                return
            }
            started = true
            executor = Executors.newFixedThreadPool(FaweConfig.parallelism) { runnable ->
                Thread(runnable, "FastAsyncWorldEdit-Edit").apply { isDaemon = true }
            }
        }
        ServerLifecycleEvents.SERVER_STOPPING.register { stopAll() }
        ServerTickEvents.END_SERVER_TICK.register { currentServer ->
            server = currentServer
            tick()
        }
    }

    /**
     * 在命令进入正常执行流程前判断是否转为后台编辑。
     *
     * 只有配置开启、命令属于会写入世界的命令、行为主体位于真实世界、玩家不在忙碌状态，
     * 并且预计方块数超过阈值（阈值 0 表示全部转换）时才会拦截并返回 true。
     *
     * @return 为 true 表示命令已经交给后台或已提示忙碌，调用方不应再同步执行它。
     */
    @JvmStatic
    fun tryDispatch(manager: PlatformCommandManager, event: CommandEvent, splitArgs: Array<String>): Boolean {
        if (!FaweConfig.asyncEdits || splitArgs.isEmpty()) {
            return false
        }
        val command = splitArgs[0]
        if (command !in ASYNC_WRITE_COMMANDS) {
            return false
        }
        val actor = event.actor
        val realWorld = (actor as? Locatable)?.extent as? CoreMcWorld ?: return false
        val session = manager.getSessionForAsync(actor)
        val ownerId = actor.uniqueId
        if (isBusy(ownerId)) {
            actor.printError(TranslatableComponent.of("fastasyncworldedit.async.busy"))
            return true
        }
        val estimate = estimate(session, splitArgs)
        if (FaweConfig.asyncThreshold > 0 && estimate <= FaweConfig.asyncThreshold) {
            return false
        }
        val proxyActor = manager.createProxyActorForAsync(actor)
        val job = AsyncEditJob(
            actor = actor,
            proxyActor = proxyActor,
            session = session,
            rawArguments = event.arguments,
            splitArgs = splitArgs,
            realWorld = realWorld,
            estimate = estimate,
            bounds = bounds(session, splitArgs, actor),
        )
        synchronized(lock) {
            if (busy.containsKey(ownerId)) {
                actor.printError(TranslatableComponent.of("fastasyncworldedit.async.busy"))
                return true
            }
            busy[ownerId] = job
        }
        val pool = executor
        if (pool == null) {
            synchronized(lock) { busy.remove(ownerId) }
            return false
        }
        actor.print(TranslatableComponent.of("fastasyncworldedit.async.started"))
        if (job.isHistoryDisabled && FaweConfig.history) {
            actor.printError(TranslatableComponent.of("fastasyncworldedit.async.no-history"))
        }
        pool.execute { runJob(manager, job) }
        return true
    }

    private fun isBusy(ownerId: UUID): Boolean = synchronized(lock) { busy.containsKey(ownerId) }

    /**
     * 判断当前线程是不是服务器主线程。
     */
    internal fun isOnServerThread(): Boolean {
        val currentServer = server
        return currentServer != null && currentServer.isSameThread
    }

    private fun runJob(manager: PlatformCommandManager, job: AsyncEditJob) {
        var error: Throwable? = null
        AsyncEditJob.setCurrent(job)
        try {
            Request.runWithRequest(Runnable { manager.executeAsyncJob(job) })
            while (!job.cancelled && job.queued.get() > 0) {
                job.checkCancelled()
                try {
                    Thread.sleep(2)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw AsyncEditCancelledException()
                }
            }
            job.checkCancelled()
        } catch (t: Throwable) {
            error = t
        } finally {
            AsyncEditJob.setCurrent(null)
        }
        val finishError = error
        runOnMain(job, Runnable { finish(job, finishError) })
    }

    private fun finish(job: AsyncEditJob, error: Throwable?) {
        val editSession = job.editSession
        if (editSession != null && error == null && !job.cancelled && !job.failed) {
            try {
                job.session.remember(editSession)
                WorldEdit.getInstance().flushBlockBag(job.proxyActor, editSession)
            } catch (t: Throwable) {
                FastAsyncWorldEditMain.LOGGER.error("Failed to finish async edit", t)
                job.failed = true
            }
        }
        if (editSession != null && (job.failed || job.cancelled || error != null)) {
            try {
                net.astrorbits.fawe.history.DiskHistories.release(editSession)
            } catch (t: Throwable) {
                FastAsyncWorldEditMain.LOGGER.warn("Failed to discard async edit history", t)
            }
        }
        job.world.clearSnapshots()
        job.finished = true
        synchronized(lock) {
            if (busy[job.ownerId] === job) {
                busy.remove(job.ownerId)
            }
        }
        val actor = job.proxyActor
        when {
            error != null && error !is AsyncEditCancelledException -> {
                FastAsyncWorldEditMain.LOGGER.error("Async edit failed", error)
                job.flushCommandMessages()
                actor.printError(TranslatableComponent.of("fastasyncworldedit.async.failed"))
            }
            job.cancelled -> {
                job.discardCommandMessages()
                actor.printError(TranslatableComponent.of("fastasyncworldedit.async.cancelled"))
            }
            job.failed -> {
                job.flushCommandMessages()
                actor.printError(TranslatableComponent.of("fastasyncworldedit.async.failed"))
            }
            else -> {
                job.flushCommandMessages()
                actor.print(
                    TranslatableComponent.of(
                        "fastasyncworldedit.async.finished",
                        TextComponent.of(job.applied.get()),
                        TextComponent.of(job.computed.get() - job.applied.get()),
                    ),
                )
            }
        }
    }

    /**
     * 在主线程执行一个动作并等待结果。已经位于服务器线程时直接执行，避免嵌套请求互相等待。
     *
     * @throws AsyncEditCancelledException 任务取消、服务器停止或执行线程被中断时抛出。
     */
    internal fun <T> callOnMain(job: AsyncEditJob, action: () -> T): T {
        job.checkCancelled()
        val currentServer = server
        if (currentServer != null && currentServer.isSameThread) {
            return action()
        }
        if (currentServer == null) {
            throw AsyncEditCancelledException()
        }
        val future = CompletableFuture<Any?>()
        val task = MainTask(job, future, false, Runnable {
            val result = action()
            future.complete(result)
        })
        synchronized(lock) {
            if (job.cancelled) {
                throw AsyncEditCancelledException()
            }
            mainTasks.addLast(task)
        }
        while (true) {
            try {
                @Suppress("UNCHECKED_CAST")
                return future.get(50, TimeUnit.MILLISECONDS) as T
            } catch (timeout: TimeoutException) {
                job.checkCancelled()
            } catch (execution: ExecutionException) {
                throw when (val cause = execution.cause) {
                    is AsyncEditCancelledException -> cause
                    is RuntimeException -> cause
                    is Error -> cause
                    else -> RuntimeException(cause)
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AsyncEditCancelledException()
            }
        }
    }

    /**
     * 把动作排到主线程任务表，不等待结果。
     */
    internal fun runOnMain(job: AsyncEditJob, action: Runnable) {
        val currentServer = server
        if (currentServer != null && currentServer.isSameThread) {
            action.run()
            return
        }
        val task = MainTask(job, null, true, action)
        synchronized(lock) {
            mainTasks.addLast(task)
        }
    }

    private fun tick() {
        val deadline = System.nanoTime() + FaweConfig.asyncTickBudgetMillis.toLong() * 1_000_000L
        var ranTask = false
        while (true) {
            val task = synchronized(lock) { mainTasks.removeFirstOrNull() } ?: break
            val taskJob = task.job
            if (taskJob != null && taskJob.cancelled && !task.always) {
                task.future?.completeExceptionally(AsyncEditCancelledException())
                continue
            }
            try {
                task.action.run()
            } catch (t: Throwable) {
                task.future?.completeExceptionally(t)
                if (task.future == null) {
                    FastAsyncWorldEditMain.LOGGER.error("Failed to run async edit main thread task", t)
                }
            }
            ranTask = true
            if (ranTask && System.nanoTime() >= deadline) {
                break
            }
        }
        tickCounter++
        if (tickCounter % 20L == 0L) {
            val jobs = synchronized(lock) { busy.values.toList() }
            for (job in jobs) {
                if (!job.cancelled && !job.finished) {
                    val progress = job.computed.get()
                    if (progress > job.lastProgressPrinted) {
                        job.lastProgressPrinted = progress
                        job.proxyActor.print(
                            TranslatableComponent.of(
                                "fastasyncworldedit.async.progress",
                                TextComponent.of(progress),
                                TextComponent.of(job.estimate),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun stopAll() {
        val jobs: List<AsyncEditJob>
        synchronized(lock) {
            jobs = busy.values.toList()
            busy.clear()
            val iterator = mainTasks.iterator()
            while (iterator.hasNext()) {
                val task = iterator.next()
                task.future?.completeExceptionally(AsyncEditCancelledException())
                if (task.always) {
                    iterator.remove()
                }
            }
        }
        for (job in jobs) {
            job.cancel()
            ChunkWriteQueue.dropQueued(job)
        }
        if (jobs.isNotEmpty()) {
            FastAsyncWorldEditMain.LOGGER.info("Cancelled {} background edits because the server is stopping", jobs.size)
        }
    }

    private fun estimate(session: com.sk89q.worldedit.LocalSession, splitArgs: Array<String>): Long {
        val command = splitArgs[0]
        if (command == "/paste") {
            return try {
                session.clipboard.clipboard.region.volume
            } catch (exception: Exception) {
                0L
            }
        }
        if (command == "undo" || command == "/undo" || command == "redo" || command == "/redo") {
            return try {
                session.getHistorySizeForAsync(command == "redo" || command == "/redo")
            } catch (exception: Exception) {
                0L
            }
        }
        val selectionVolume = try {
            session.selection.volume
        } catch (exception: Exception) {
            0L
        }
        if (selectionVolume > 0L) {
            return selectionVolume
        }
        val numbers = ArrayList<Double>()
        for (index in 1 until splitArgs.size) {
            splitArgs[index].toDoubleOrNull()?.let { numbers.add(it) }
        }
        if (command == "/fill" || command == "/fillr" || command == "/line" || command == "/curve") {
            if (numbers.size >= 6) {
                val start = numbers.size - 6
                val dx = kotlin.math.abs(numbers[start + 3] - numbers[start]) + 1.0
                val dy = kotlin.math.abs(numbers[start + 4] - numbers[start + 1]) + 1.0
                val dz = kotlin.math.abs(numbers[start + 5] - numbers[start + 2]) + 1.0
                return (dx * dy * dz).toLong().coerceAtLeast(0L)
            }
            return 0L
        }
        if (numbers.isEmpty()) {
            return 0L
        }
        val max = numbers.maxOf { kotlin.math.abs(it) }
        if (max <= 0.0 || max > 1e6) {
            return Long.MAX_VALUE / 4
        }
        return (max * max * max).toLong().coerceAtLeast(0L)
    }

    /**
     * 估算这次命令会改动的区域，用来让 [JobWorld] 提前按范围抓取区段快照。
     *
     * 估算只影响性能：粘贴命令按剪贴板区域和平移后的落点计算，其他命令按当前选区计算，
     * 算不出来或没有选区时返回 null，让快照抓取退回小窗口。
     *
     * @param session 发起编辑的会话。
     * @param splitArgs 命令拆分后的参数。
     * @param actor 发起编辑的行为主体，用于查询粘贴落点。
     * @return 估算的区域范围；无法估算时为 null。
     */
    private fun bounds(
        session: com.sk89q.worldedit.LocalSession,
        splitArgs: Array<String>,
        actor: Actor,
    ): JobBounds? {
        val command = splitArgs[0]
        if (command == "/paste") {
            return try {
                val clipboard = session.clipboard.clipboard
                val region = clipboard.region
                val atOrigin = splitArgs.any {
                    it.length > 1 && it[0] == '-' && it[1] != '-' && !it[1].isDigit() && it.substring(1).contains('o')
                }
                val to = if (atOrigin) clipboard.origin else session.getPlacementPosition(actor)
                val shift = to.subtract(clipboard.origin)
                JobBounds(
                    region.minimumPoint.x() + shift.x(),
                    region.minimumPoint.y() + shift.y(),
                    region.minimumPoint.z() + shift.z(),
                    region.maximumPoint.x() + shift.x(),
                    region.maximumPoint.y() + shift.y(),
                    region.maximumPoint.z() + shift.z(),
                )
            } catch (exception: Exception) {
                null
            }
        }
        if (command == "undo" || command == "/undo" || command == "redo" || command == "/redo") {
            return null
        }
        return try {
            val region = session.selection
            val min = region.minimumPoint
            val max = region.maximumPoint
            JobBounds(min.x(), min.y(), min.z(), max.x(), max.y(), max.z())
        } catch (exception: Exception) {
            null
        }
    }

    private class MainTask(
        val job: AsyncEditJob?,
        val future: CompletableFuture<Any?>?,
        val always: Boolean,
        val action: Runnable,
    )
}

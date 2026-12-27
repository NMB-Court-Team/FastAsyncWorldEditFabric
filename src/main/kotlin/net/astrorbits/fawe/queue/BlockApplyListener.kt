package net.astrorbits.fawe.queue

/**
 * 后台编辑写入队列的生命周期回调。
 *
 * 每个进入 [ChunkWriteQueue] 的方块只回调一次：写入世界或者被丢弃。
 * 回调可能在服务器线程或后台线程上执行，实现需要是线程安全的。
 */
interface BlockApplyListener {
    /**
     * 一个方块已经入队。可能与 [onBlockApplied] 或 [onBlockDropped] 在不同线程上先后发生。
     */
    fun onBlockQueued()

    /**
     * 一个方块已经写进世界。
     */
    fun onBlockApplied()

    /**
     * 一个方块被丢弃，没有写进世界。
     */
    fun onBlockDropped()

    /**
     * 任务是否已经被取消。服务器线程会在写入前检查，取消后剩余方块不再写入。
     */
    fun isCancelled(): Boolean = false
}

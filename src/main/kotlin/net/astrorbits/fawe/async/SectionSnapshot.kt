package net.astrorbits.fawe.async

import com.sk89q.worldedit.world.biome.BiomeType
import com.sk89q.worldedit.world.biome.BiomeTypes
import com.sk89q.worldedit.world.block.BaseBlock
import com.sk89q.worldedit.world.block.BlockState
import com.sk89q.worldedit.world.block.BlockTypes
import org.enginehub.linbus.tree.LinCompoundTag

/**
 * 一个 16×16×16 区段在后台编辑里的只读快照。
 *
 * 方块状态、方块实体标签和生物群系在服务器线程复制一次，之后后台线程只读这份副本。
 * 后台任务自己写入的方块会同时改到对应的快照里，因此同一任务后续读到的是自己写过的状态。
 */
internal class SectionSnapshot(
    private val states: Array<BlockState>,
    private val blockEntities: HashMap<Int, BaseBlock>,
    private val biomes: Array<BiomeType>,
) {
    private fun index(localX: Int, localY: Int, localZ: Int): Int =
        (localY shl 8) or (localZ shl 4) or localX

    fun getState(localX: Int, localY: Int, localZ: Int): BlockState =
        states[index(localX, localY, localZ)]

    fun getFullBlock(localX: Int, localY: Int, localZ: Int): BaseBlock {
        val index = index(localX, localY, localZ)
        return blockEntities[index] ?: states[index].toBaseBlock()
    }

    fun getBiome(localX: Int, localY: Int, localZ: Int): BiomeType {
        val index = ((localY shr 2) shl 4) or ((localZ shr 2) shl 2) or (localX shr 2)
        return biomes[index]
    }

    @Synchronized
    fun setBiome(localX: Int, localY: Int, localZ: Int, biome: BiomeType) {
        val index = ((localY shr 2) shl 4) or ((localZ shr 2) shl 2) or (localX shr 2)
        biomes[index] = biome
    }

    @Synchronized
    fun setBlock(localX: Int, localY: Int, localZ: Int, state: BlockState, nbt: LinCompoundTag?) {
        val index = index(localX, localY, localZ)
        states[index] = state
        if (nbt != null) {
            blockEntities[index] = state.toImmutableState().toBaseBlock(nbt)
        } else {
            blockEntities.remove(index)
        }
    }

    companion object {
        val EMPTY: SectionSnapshot by lazy {
            val air = BlockTypes.AIR?.defaultState ?: error("AIR block type is missing")
            val plains = BiomeTypes.PLAINS ?: error("PLAINS biome type is missing")
            val states = Array(4096) { air }
            val biomes = Array(64) { plains }
            SectionSnapshot(states, HashMap(), biomes)
        }
    }
}

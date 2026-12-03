package com.zonlong.beloong.mixin.explorerscompass;

import com.zonlong.beloong.BeLoongCore;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 让【结构罗盘】（Explorer's Compass）只列出<strong>当前维度里真的会生成</strong>的结构。
 *
 * <p><b>根因</b>：Explorer's Compass 3.4.0 的
 * {@code StructureUtils.getAllowedStructureKeys(ServerLevel)}（javap 实测，方法体只做两件过滤：
 * {@code structureIsBlacklisted} 走 {@code explorerscompass-common.toml} 的黑名单正则、
 * {@code structureIsHidden} 走结构 tag）遍历的是<strong>整个 Structure 注册表</strong>，
 * <strong>完全不看维度</strong>；而真正搜索时
 * {@code SearchWorkerManager.createWorkers} 对每个结构取
 * {@code ChunkGeneratorStructureState.getPlacementsForStructure(holder)}，返回空列表就直接
 * 不建 worker、{@code start()} 返回 false ⇒ 客户端立刻显示"找不到结构"。</p>
 *
 * <p>原版 {@code ChunkGeneratorStructureState.generatePositions}（1.21.1，
 * {@code ChunkGeneratorStructureState.java:81-106}）只为"结构自己也在该维度的某个
 * {@code structure_set} 里、且 biome 与本维度 {@code possibleBiomes()} 有交集"的结构登记
 * placement ⇒ <strong>结构集被清空 / 结构集没在本维度落 biome 的结构，在手头这个维度里永远搜不到</strong>。
 * 本整合包把【灾变】【地牢浮现之时】【逆卡巴拉】等 112 个结构整体迁进
 * {@code beloong:disaster_*} / {@code the_end_*} / {@code the_nether_*} 结构集，并把它们原来的
 * {@code structure_set} 覆盖成 {@code "structures": []}（81 个）⇒ 在主世界用罗盘点这些条目
 * 必然秒失败（issue PorkChop-ZLG/BeLoong#383）。</p>
 *
 * <p><b>做法</b>：在 {@code getAllowedStructureKeys} 的 RETURN 处用同一份 placement 数据把
 * "本维度没有 placement"的条目剔掉，让罗盘列表 == 罗盘真的能搜到的集合；结构在被迁移到的维度
 * （如 {@code beloong:disaster}）里照常列出、照常可搜。失败时（异常）保留原始列表，属于纯降级。</p>
 *
 * <p><b>为什么 RETURN 注入也必须写 {@code cancellable = true}</b>：
 * {@code CallbackInfoReturnable.setReturnValue} 内部走 {@code CallbackInfo.cancel()}，
 * 非 cancellable 的回调会抛 {@code CancellationException}（"The call ... is not cancellable."），
 * 而本方法自带 {@code catch (Throwable)} 兜底 ⇒ 漏写就不会报错，只会每 tick 记一条 ERROR 并静默不生效。
 * 同类写法见 {@code mixin/terrablender/RegionsGetMixin}。</p>
 *
 * <p>目标模组 {@code explorerscompass} 是本整合包内置、不在 Gradle 依赖里 ⇒ 用字符串 {@code targets}
 * + {@code @Pseudo} + {@code require = 0}（模组缺席 / 上游改名都退化为静默不生效）；
 * {@code mods.toml} 里已补 {@code type="optional"} 声明。</p>
 */
@Pseudo
@Mixin(targets = "com.chaosthedude.explorerscompass.util.StructureUtils", remap = false)
public abstract class ExplorersCompassStructureListMixin {

    /**
     * 剔除在 {@code level} 所在维度没有任何 {@code StructurePlacement} 的结构条目。
     */
    @Inject(method = "getAllowedStructureKeys", at = @At("RETURN"),
            cancellable = true, remap = false, require = 0)
    private static void beloong$dropStructuresWithoutPlacement(ServerLevel level,
                                                              CallbackInfoReturnable<List<ResourceLocation>> cir) {
        List<ResourceLocation> allowed = cir.getReturnValue();
        if (allowed == null || allowed.isEmpty()) {
            return;
        }
        try {
            ChunkGeneratorStructureState structureState = level.getChunkSource().getGeneratorState();
            Registry<Structure> structureRegistry =
                    level.registryAccess().registryOrThrow(Registries.STRUCTURE);
            List<ResourceLocation> kept = new ArrayList<>(allowed.size());
            for (ResourceLocation key : allowed) {
                Optional<Holder.Reference<Structure>> holder = structureRegistry.getHolder(key);
                if (holder.isEmpty()) {
                    continue;
                }
                if (structureState.getPlacementsForStructure(holder.get()).isEmpty()) {
                    continue;
                }
                kept.add(key);
            }
            if (kept.size() == allowed.size()) {
                return;
            }
            if (kept.isEmpty()) {
                // 兜底：宁可保留原始列表，也不要把罗盘清空（例如维度结构集尚未就绪的极端时机）
                BeLoongCore.LOGGER.warn(
                        "[BeLoong] explorers compass: filter would remove every structure in {} ({} listed), keeping the unfiltered list",
                        level.dimension().location(), allowed.size());
                return;
            }
            BeLoongCore.LOGGER.debug(
                    "[BeLoong] explorers compass: dropped {} structure(s) without placement in {} ({} -> {})",
                    allowed.size() - kept.size(), level.dimension().location(),
                    allowed.size(), kept.size());
            cir.setReturnValue(kept);
        } catch (Throwable t) {
            BeLoongCore.LOGGER.error(
                    "[BeLoong] explorers compass: structure list filter failed for {}, keeping the unfiltered list",
                    level.dimension().location(), t);
        }
    }
}

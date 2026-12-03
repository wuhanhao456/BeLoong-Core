package com.zonlong.beloong.mixin.dragonsurvival;

import by.dragonsurvivalteam.dragonsurvival.common.capability.DragonStateProvider;
import by.dragonsurvivalteam.dragonsurvival.registry.datagen.loot.DragonHeartLootModifier;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.parameters.LootContextParam;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 修复 PorkChop-ZLG/BeLoong#488「钻石尖刺处死怪物不掉龙心」。
 *
 * <h3>根因（第三方行为，不改第三方源码）</h3>
 * 龙心的怪物掉落由 Dragon Survival（2.0.71）的全局战利品修改器
 * {@code by.dragonsurvivalteam.dragonsurvival.registry.datagen.loot.DragonHeartLootModifier#doApply}
 * 负责。按该 jar 的字节码 + LineNumberTable：
 *
 * <pre>
 *   :77  THIS_ENTITY          = context.getParamOrNull(LootContextParams.THIS_ENTITY)
 *   :78  必须是 LivingEntity，:81 不能是 Player
 *   :83  player = context.getParamOrNull(LootContextParams.LAST_DAMAGE_PLAYER)   ← 第 2 个 getParamOrNull
 *   :85  if (player == null) return generatedLoot;                              ← 尖刺击杀在这里被拦掉
 *   :88  if (!DragonStateProvider.isDragon(player)) return generatedLoot;
 *        之后按最大生命值分档（≥14 且 &lt;20 碎片 / ≥20 且 &lt;50 脆弱龙心 / ≥50 远古龙心）+ tag + 概率
 * </pre>
 *
 * <p>而原版 {@code LivingEntity#dropFromLootTable}（neoforge-21.1.236 源码 1520-1523 行）只在
 * {@code hitByPlayer && this.lastHurtByPlayer != null} 时才把 LAST_DAMAGE_PLAYER 塞进
 * {@code LootParams}。Spiky Spikes 的 {@code fuzs.spikyspikes.world.damagesource.SpikeDamageSource}
 * 不携带任何实体（{@code getEntity()} / {@code getDirectEntity()} 都是 null）——它的
 * {@code FakePlayerAttackHelper.attack} 只通过 accessor 调了 {@code setLastHurtByPlayerTime}，
 * 从不设置 {@code lastHurtByPlayer}；该模组自己也只 mixin 了
 * {@code LootItemKilledByPlayerCondition}（原版条件），对**直接读 LootContext 参数**的全局战利品
 * 修改器无效。⇒ 尖刺击杀时 LAST_DAMAGE_PLAYER 缺失，DS 在 :85 提前 return，龙心永远不掉。</p>
 *
 * <h3>本修复</h3>
 * 只 Redirect {@code doApply} 里**第 2 个** {@code LootContext#getParamOrNull} 调用（即读取
 * LAST_DAMAGE_PLAYER 的那一次），不改 DS 的分档 / tag / 概率 / 抢夺附魔逻辑：原值非 null 时原样返回；
 * 原值为 null 且伤害类型是 {@code spikyspikes:spike} 时，在死亡点（ORIGIN）32 格内找最近的、
 * 非旁观者的龙裔玩家作为击杀者，交给 DS 继续判定。找不到玩家则维持原行为。
 *
 * <p>为什么是「最近的龙裔玩家」而不是尖刺放置者：Spiky Spikes 的方块/方块实体不记录放置者
 * （NBT 里只有 enchantments / repairCost），拿不到归属；而能刺死生物的尖刺必然处在被 tick 的区块里，
 * 通常就是有玩家在附近。半径 {@link #BELOONG$SEARCH_RADIUS} 是唯一旋钮，需要放宽/收紧就改它。</p>
 *
 * <p>⚠️ 依赖 DS 的 {@code doApply} 里「第 2 个 getParamOrNull 就是 LAST_DAMAGE_PLAYER」这一事实
 * （ordinal = 1）。DS 若删/改这两个调用：调用点不足 2 个时本 mixin 启动期 fail-fast（全局默认
 * {@code injectors.defaultRequire = 1}）；若只是在前面多插一个 getParamOrNull，则注入点会错位，
 * 由处理器里的 {@code param != LAST_DAMAGE_PLAYER} 自校验兜底成「原样返回」（不崩、也不再修 bug）。
 * 两种情况都需实机验收确认。</p>
 */
@Mixin(DragonHeartLootModifier.class)
public abstract class DragonHeartLootModifierMixin {

    /** {@code spikyspikes:spike} 伤害类型（刻意不引用 Spiky Spikes 的类，避免新增编译期依赖）。 */
    private static final ResourceKey<DamageType> BELOONG$SPIKE_DAMAGE_TYPE =
            ResourceKey.create(Registries.DAMAGE_TYPE, ResourceLocation.fromNamespaceAndPath("spikyspikes", "spike"));

    /** 以死亡点为中心搜索龙裔玩家的半径（格）。 */
    private static final double BELOONG$SEARCH_RADIUS = 32.0D;

    @Redirect(
            method = "doApply",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/storage/loot/LootContext;getParamOrNull(Lnet/minecraft/world/level/storage/loot/parameters/LootContextParam;)Ljava/lang/Object;",
                    ordinal = 1,
                    remap = false
            ),
            remap = false
    )
    private static Object beloong$spikeKillCredit(LootContext context, LootContextParam<?> param) {
        Object original = context.getParamOrNull(param);

        // 注入点自校验：ordinal 若因 DS 改写法而错位，这里会拿到别的 param —— 此时原样返回，行为不变，
        // 不会把 Player 塞进一个本该是 THIS_ENTITY 的位置（那会在后续 checkcast 处 CCE）。
        // 原值非 null 时（正常玩家击杀等）也完全交还 DS 原逻辑。
        if (param != LootContextParams.LAST_DAMAGE_PLAYER || original != null) {
            return original;
        }

        // 只给尖刺伤害兜底；其它间接伤害（摔落 / 岩浆 / 仙人掌等）保持原行为
        DamageSource source = context.getParamOrNull(LootContextParams.DAMAGE_SOURCE);
        if (source == null || !source.is(BELOONG$SPIKE_DAMAGE_TYPE)) {
            return null;
        }

        Vec3 origin = context.getParamOrNull(LootContextParams.ORIGIN);
        if (origin == null) {
            return null;
        }

        ServerLevel level = context.getLevel();

        // 必须限定龙裔：多人场景下，非龙玩家站在更近处不应把更远的龙玩家挤掉（DS 的 :88 会直接 return）。
        return level.getNearestPlayer(
                origin.x, origin.y, origin.z,
                BELOONG$SEARCH_RADIUS,
                EntitySelector.NO_SPECTATORS.and(entity -> entity instanceof Player && DragonStateProvider.isDragon(entity))
        );
    }
}

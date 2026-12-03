package com.zonlong.beloong.compat.ftbchunks;

import com.mojang.logging.LogUtils;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import org.slf4j.Logger;

/**
 * FTB Chunks 兼容：放行玩家用龙吟号角（{@code iceandfire:dragon_horn*}）收回自有冰/火/雷龙。
 *
 * <h2>(a) 症状与根因</h2>
 * 龙站在<b>他人</b>已认领区块里、且该地块的「实体交互模式」为 allies / private 时，FTB Chunks 会取消
 * {@link PlayerInteractEvent.EntityInteract} 与 {@link PlayerInteractEvent.EntityInteractSpecific}
 * 两个事件（前者的判定用的是<b>目标实体</b>坐标，见 {@code FTBChunks#interactEntity}；后者用的是
 * <b>玩家</b>坐标，见 {@code FTBChunksForge#entityInteractSpecific}），
 * 而原版链路在事件被取消时直接返回，<b>到不了</b>
 * {@code ItemStack#interactLivingEntity}（龙吟号角的收回逻辑就在那里）⇒ 号角收不回龙。
 *
 * <h2>(b) 为什么用 {@link EventPriority#LOWEST} + {@code receiveCanceled = true}</h2>
 * FTB Chunks 的实体交互保护经 architectury 桥接，以 <b>默认（NORMAL）</b> 优先级回写
 * {@code setCanceled(true)}；只有排在它之后（{@code LOWEST}）才读得到「已被取消」这一状态并撤销它。
 * <b>只调优先级不够</b>：NeoForge 事件总线默认<b>不</b>把已取消的事件派发给未声明
 * {@code receiveCanceled} 的监听器（{@code SubscribeEventListener#invoke} 里按
 * {@code subInfo.receiveCanceled()} 短路）⇒ 两个处理器都必须显式写 {@code receiveCanceled = true}，
 * 否则本类永远不会被调用，表现为「补丁静默无效」。
 *
 * <h2>(c) 为什么必须三者同时判定</h2>
 * <ul>
 *   <li>只判「事件被取消」就撤销 ⇒ 等于关掉领地保护；</li>
 *   <li>只判实体是龙 ⇒ 会放行喂食 / 骑乘 / 开龙物品栏等交互；</li>
 *   <li>号角 id + {@link TamableAnimal#isOwnedBy} + {@code iceandfire} 命名空间三者同时成立，
 *       才把作用域压到「主人用号角收回自己的冰/火/雷龙」这一种交互上
 *       —— 这正是 issue 建议的「校验龙的主人而非地皮交互权限」。</li>
 * </ul>
 *
 * <h2>(d) 边界</h2>
 * 只放行上述一种交互；其他任何被 FTB Chunks 取消的实体交互保持原样（不在这里做通用放行）。
 *
 * <h2>(e) 已知取舍</h2>
 * 若其他保护模组也在 {@code LOWEST} 或更晚取消，本处理器撤销后仍会被重新取消 —— 这是<b>刻意</b>的：
 * 不覆盖别的保护模组，只解除 FTB Chunks 对「收回自有龙」这一动作的拦截。
 */
public final class DragonHornClaimPassHandler {

    private static final Logger LOGGER = LogUtils.getLogger();

    private DragonHornClaimPassHandler() {
    }

    public static void register() {
        DragonHornClaimPassHandler handler = new DragonHornClaimPassHandler();
        NeoForge.EVENT_BUS.register(handler);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (!event.isCanceled()) {
            return;
        }
        if (!shouldReleaseDragonHorn(event.getEntity(), event.getItemStack(), event.getTarget())) {
            return;
        }
        event.setCanceled(false);
        event.setCancellationResult(InteractionResult.PASS);
        logRelease(event.getTarget());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        if (!event.isCanceled()) {
            return;
        }
        if (!shouldReleaseDragonHorn(event.getEntity(), event.getItemStack(), event.getTarget())) {
            return;
        }
        event.setCanceled(false);
        event.setCancellationResult(InteractionResult.PASS);
        logRelease(event.getTarget());
    }

    /**
     * 判定这次被取消的交互是否就是「主人用龙吟号角收回自有龙」。
     *
     * <p>按「最便宜 → 最贵」短路：服务端玩家 → 模组在场 → 手上物品 id → 目标实体归属。
     * 只认服务端 {@link ServerPlayer}：FTB 的两处保护本就只对服务端玩家生效，客户端本地预测不改。
     */
    private static boolean shouldReleaseDragonHorn(Player player, ItemStack stack, Entity target) {
        if (!(player instanceof ServerPlayer owner)) {
            return false;
        }
        if (!ModList.get().isLoaded("ftbchunks")) {
            return false;
        }
        if (!isDragonHorn(stack)) {
            return false;
        }
        return isOwnedIceAndFireDragon(target, owner);
    }

    /** 号角有 {@code dragon_horn} / {@code _fire} / {@code _ice} / {@code _lightning} 四个物品 id，同一实现类。 */
    private static boolean isDragonHorn(ItemStack stack) {
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return "iceandfire".equals(id.getNamespace()) && id.getPath().startsWith("dragon_horn");
    }

    /**
     * 目标必须是 {@code iceandfire} 命名空间下的龙，且归属判定走原版 {@link TamableAnimal#isOwnedBy}
     * —— Ice and Fire 的 {@code DragonBaseEntity} 就是 {@link TamableAnimal} 的子类（javap 实测），
     * 因此这里不需要编译期依赖 iceandfire。
     */
    private static boolean isOwnedIceAndFireDragon(Entity target, Player owner) {
        if (!(target instanceof TamableAnimal tamable) || !tamable.isOwnedBy(owner)) {
            return false;
        }
        ResourceLocation typeId = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType());
        return "iceandfire".equals(typeId.getNamespace()) && typeId.getPath().contains("dragon");
    }

    private static void logRelease(Entity target) {
        LOGGER.debug("[BeLoong] ftbchunks: released dragon horn recall of {} from claim protection",
                BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()));
    }
}

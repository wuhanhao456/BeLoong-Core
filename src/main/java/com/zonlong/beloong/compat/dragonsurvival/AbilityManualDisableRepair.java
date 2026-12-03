package com.zonlong.beloong.compat.dragonsurvival;

import by.dragonsurvivalteam.dragonsurvival.common.capability.DragonStateProvider;
import by.dragonsurvivalteam.dragonsurvival.network.magic.SyncDisableAbility;
import by.dragonsurvivalteam.dragonsurvival.registry.attachments.MagicData;
import by.dragonsurvivalteam.dragonsurvival.registry.dragon.ability.DragonAbility;
import by.dragonsurvivalteam.dragonsurvival.registry.dragon.ability.DragonAbilityInstance;
import com.zonlong.beloong.BeLoongCore;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 清理「数据说不许手动停用、存档里却记着手动停用」的技能状态。
 *
 * <h3>问题</h3>
 * Dragon Survival 的技能实例把<b>手动停用</b>标记写进存档
 * （{@code DragonAbilityInstance.CODEC} 的 {@code is_manually_disabled}），而它<b>没有任何自愈路径</b>：
 * <ul>
 *   <li>{@code DragonAbilityInstance.tick} 的自动恢复判据是
 *       {@code !isManuallyDisabled && ...}（{@code :98}）——手动停用被这条前置条件整体挡住；</li>
 *   <li>死亡、重生、换维度、重新登录都不会清它（{@code MagicData} 附件按原样序列化）；</li>
 *   <li>唯一的清除入口是玩家再到技能面板里 Ctrl + 点击一次
 *       （{@code AbilityButton:127} → {@code SyncDisableAbility}）。</li>
 * </ul>
 * 于是被误停用的<b>纯被动词能</b>会永久失效。以太龙的飞行正是这样来的：
 * {@code aether_wings} 是 passive，靠其中的 {@code dragonsurvival:flight} 实体效果给
 * {@code FlightData.hasFlight}；技能一旦停用，{@code FlightEffect.remove} 把 {@code hasFlight}
 * 置 false，{@code ToggleFlight.handleServer} 随后以 {@code Result.DISABLED} 拒绝展翅，而对玩家
 * 而言就是「不知为啥突然不能飞了」（issue #426）。
 *
 * <h3>修复</h3>
 * 数据里已声明 {@code can_be_manually_disabled: false} 的技能，其手动停用标记本身就与数据矛盾——
 * 这种状态只可能来自「数据改过之后」或「旧版本/其它途径写下的存档」。在
 * <b>登录 / 重生 / 换维度</b>三个入口（都是服务端主线程，可安全改玩家状态）扫一遍，把这类矛盾
 * 清理掉并同步给客户端。清理后被动技能会在下一 tick 重新生效，龙重新按 G 展翅即可飞。
 *
 * <p>不新增任何状态副本：判据只读 DS 的 {@code canBeManuallyDisabled()} 与
 * {@code isDisabled(true)}，清理由 DS 自己的 {@code setDisabled(player, false, true)} 完成
 * （含 {@code setActive} → {@code FlightEffect.apply} 的既有链路）。</p>
 */
@EventBusSubscriber(modid = BeLoongCore.MODID)
public final class AbilityManualDisableRepair {

    private static final Logger LOGGER = LoggerFactory.getLogger(AbilityManualDisableRepair.class);

    private AbilityManualDisableRepair() {
    }

    @SubscribeEvent
    public static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        repair(event.getEntity());
    }

    @SubscribeEvent
    public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
        repair(event.getEntity());
    }

    @SubscribeEvent
    public static void onPlayerChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        repair(event.getEntity());
    }

    /**
     * 清除该玩家身上「不可手动停用却记着手动停用」的技能。
     *
     * @param player 刚登录 / 重生 / 换维度的玩家，非龙直接跳过
     */
    private static void repair(Player player) {
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        if (!DragonStateProvider.isDragon(serverPlayer)) {
            return;
        }

        // 先取快照再改：setDisabled 会触发 setActive → 效果移除，不直接写技能表，
        // 但这里仍按快照遍历，避免将来 DS 改动引入并发修改
        List<Map.Entry<ResourceKey<DragonAbility>, DragonAbilityInstance>> snapshot =
                new ArrayList<>(MagicData.getData(serverPlayer).getAbilities().entrySet());

        for (Map.Entry<ResourceKey<DragonAbility>, DragonAbilityInstance> entry : snapshot) {
            DragonAbilityInstance ability = entry.getValue();
            if (ability.value().canBeManuallyDisabled() || !ability.isDisabled(true)) {
                continue;
            }

            ability.setDisabled(serverPlayer, false, true);
            PacketDistributor.sendToPlayer(serverPlayer, new SyncDisableAbility(entry.getKey(), false, true));

            LOGGER.info("[BeLoong] ability_disable_repair: cleared stale manual disable of '{}' for {}",
                    entry.getKey().location(), serverPlayer.getGameProfile().getName());
        }
    }
}

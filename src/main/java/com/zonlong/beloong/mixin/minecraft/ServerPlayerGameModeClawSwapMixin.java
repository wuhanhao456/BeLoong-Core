package com.zonlong.beloong.mixin.minecraft;

import by.dragonsurvivalteam.dragonsurvival.registry.attachments.ClawInventoryData;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 让爪牙槽工具覆盖原版的「延迟破坏」路径 —— 上游 issue PorkChop-ZLG/BeLoong#462
 * （龙形态飞行悬停挖矿时侧边爪牙槽的工具不生效：方块消失但不掉落、耐久与时运/效率也都不生效）。
 *
 * <h3>根因</h3>
 * Dragon Survival 的 tool_swap 只在两处换手（{@code dragonsurvival.mixins.json} 的
 * {@code tool_swap.*} 共 4 个 mixin）：
 * <ul>
 *   <li>{@code ServerPlayerGameMode.handleBlockBreakAction} 的 HEAD / RETURN</li>
 *   <li>{@code ServerPlayerGameMode.incrementDestroyProgress} 的 HEAD / RETURN</li>
 * </ul>
 * 而原版 {@code ServerPlayerGameMode.handleBlockBreakAction} 的 STOP_DESTROY_BLOCK 分支在
 * {@code f1 < 0.7F} 时不会当场破坏方块，而是置 {@code hasDelayedDestroy}，
 * 真正的破坏发生在 {@code ServerPlayerGameMode.tick()}：{@code incrementDestroyProgress(...) >= 1.0F}
 * 之后调用 {@code destroyBlock(pos)}。这条调用<b>完全在换手窗口之外</b>，
 * 此时主手是 {@code ClawInventoryData.storedMainHandTool}（龙爪/空手），爪牙槽工具还躺在爪槽里。
 * <p>
 * {@code destroyBlock} 里掉落判定是 {@code blockstate.canHarvestBlock(level, pos, player)}：
 * 它读 {@code inventory.getSelected()}（= 主手）。主手不是镐 ⇒ 对 {@code requiresCorrectToolForDrops}
 * 的方块判定为 false（DS 的 {@code dropBlocksMinedByPaw} 兜底会走
 * {@code canHarvestWithPaw} → {@code HarvestBonuses.canHarvest}，没有 harvest bonus 数据时恒为 false）
 * ⇒ {@code removeBlock(pos, state, false)}：方块消失、<b>不掉落</b>，{@code mineBlock} 也没对工具扣耐久。
 * 手上拿镐时 {@code getSelected()} 就是镐 ⇒ 掉落正常，与 issue 里「手上正常、爪槽不掉落」的现象一致。
 *
 * <h3>修法</h3>
 * 在 {@code destroyBlock} 的 HEAD/RETURN 成对补一次爪牙槽换手（复用 DS 自己的
 * {@link ClawInventoryData#swapStart(net.minecraft.world.entity.player.Player, BlockState)} /
 * {@link ClawInventoryData#swapFinish(net.minecraft.world.entity.player.Player)}，不复制选工具算式）。
 * 正常路径上 DS 已经在换手窗口内（{@code switchedTool == true}）⇒ 本 mixin 直接跳过，不碰它的层级计数。
 *
 * <h3>为什么只由最外层调用负责还手</h3>
 * {@code destroyBlock} 是递归入口：DS 的 {@code DragonDestructionHandler.destroyBlocksInRadius}
 * 在 {@code fireBlockBreak}（destroyBlock 第一行）里取消事件，并对半径内每个方块再调
 * {@code player.gameMode.destroyBlock(...)}。若每个嵌套调用都成对 swapStart/swapFinish，
 * 一旦某次 {@code swapStart} 因找不到匹配的爪槽工具而早退（slot == -1，此时不增
 * {@code toolSwapLayer}），配对的 {@code swapFinish} 仍会减层级 ⇒ 提前还手、工具中途回爪槽。
 * 因此这里用一次性的深度计数：只有最外层负责换手与归还，嵌套调用原样透传
 * （工具已由外层放进主手，掉落判定同样成立，连锁挖掘的方块也一并修正）。
 *
 * <h3>未覆盖</h3>
 * 本修复只补「掉落/工具判定」，不改变「方块先回溯一下再消失」这一视觉表现
 * （那来自客户端与服务端破坏进度不同步，属另一条链路，改动面与实机验证成本都更大）。
 *
 * @see ClawInventoryData
 */
@Mixin(ServerPlayerGameMode.class)
public class ServerPlayerGameModeClawSwapMixin {

    @Shadow(remap = false)
    @Final
    protected ServerPlayer player;

    /** destroyBlock 的递归深度（DS 连锁挖掘会嵌套调用）。 */
    @Unique
    private int beloong$destroyDepth;

    /** 本次最外层调用是否真的把爪牙槽工具换到了主手（换手成功才需要归还）。 */
    @Unique
    private boolean beloong$clawSwapped;

    @Inject(method = "destroyBlock", at = @At("HEAD"), remap = false)
    private void beloong$swapClawToolBeforeDestroy(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (++this.beloong$destroyDepth > 1) {
            return;
        }
        ClawInventoryData data = ClawInventoryData.getData(this.player);
        // DS 的换手窗口内（handleBlockBreakAction / incrementDestroyProgress）→ 保持不动
        if (data.switchedTool) {
            return;
        }
        data.swapStart(this.player, this.player.level().getBlockState(pos));
        this.beloong$clawSwapped = data.switchedTool;
    }

    @Inject(method = "destroyBlock", at = @At("RETURN"), remap = false)
    private void beloong$restoreClawToolAfterDestroy(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (this.beloong$destroyDepth == 1 && this.beloong$clawSwapped) {
            this.beloong$clawSwapped = false;
            ClawInventoryData.getData(this.player).swapFinish(this.player);
        }
        this.beloong$destroyDepth--;
    }
}

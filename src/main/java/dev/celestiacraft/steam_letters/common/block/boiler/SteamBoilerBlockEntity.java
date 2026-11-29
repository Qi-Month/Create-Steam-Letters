package dev.celestiacraft.steam_letters.common.block.boiler;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.simibubi.create.api.boiler.BoilerHeater;
import com.simibubi.create.content.fluids.tank.FluidTankBlockEntity;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock;
import com.simibubi.create.foundation.fluid.SmartFluidTank;

import dev.celestiacraft.steam_letters.api.machine.heat.IHeatSource;
import dev.celestiacraft.steam_letters.api.machine.ISteamEngineBlock;
import dev.celestiacraft.steam_letters.api.machine.SteamEngineSpec;
import dev.celestiacraft.steam_letters.api.SlTranKeys;
import dev.celestiacraft.steam_letters.client.lang.SlLang;
import dev.celestiacraft.steam_letters.config.common.SteamBoilerConfig;
import dev.celestiacraft.steam_letters.config.common.SteamConfig;
import dev.celestiacraft.steam_letters.tags.SlFluidTags;
import lombok.Getter;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.templates.FluidTank;
import net.minecraftforge.fluids.FluidStack;

/**
 * 多方块锅炉储罐的方块实体.
 * <p>
 * 结构成形与容量规则沿用原版的流体储罐, 但储罐分成两个槽: 槽 0 存水且只可注入,
 * 槽 1 存蒸汽且只可抽出. 结构下方一层热源的热量等级决定等级, 等级决定每 tick 的产汽量.
 */
public class SteamBoilerBlockEntity extends FluidTankBlockEntity {
	public static final int TANK_WATER = 0;
	public static final int TANK_STEAM = 1;

	/**
	 * 内置青铜蒸汽锅炉的默认参数: 每个方块的两个槽各 10000 mB, 每级每 tick 产 12 mB 蒸汽.
	 */
	public static final int DEFAULT_CAPACITY = 10000;
	public static final double DEFAULT_PRODUCTION = 12.0D;

	/**
	 * KubeJS 注册的锅炉自己建方块实体类型, 不经过 Registrate, 客户端要按这里登记的类型补渲染器.
	 */
	public static final List<BlockEntityType<SteamBoilerBlockEntity>> DYNAMIC_TYPES = new ArrayList<>();

	private static final String NBT_STEAM_TANK = "SteamTank";
	private static final String NBT_TANK_CONTENT = "TankContent";
	private static final String NBT_PENDING = "Pending";
	private static final String NBT_COMPONENT = "SteamComponent";
	private static final String NBT_SUPERHEATED = "Superheated";
	private static final String NBT_LEVEL = "BoilerLevel";
	private static final String NBT_BURNERS = "Burners";
	private static final String NBT_NORMAL_BURNERS = "NormalBurners";

	/**
	 * 等级上限, 与原版锅炉一致; 每 4 个方块才允许 1 级, 因此满级需要 72 个方块.
	 */
	public static final double MAX_LEVEL = 18.0D;
	private static final double BLOCKS_PER_LEVEL = 4.0D;
	public static final int MIN_WIDTH = 2;
	private static final int HEAT_SAMPLE_RATE = 5;

	private static final float SUPERHEATED_HEAT = 2.0F;
	private static final float GAUGE_LERP = 0.25F;

	@Getter
	private final SmartFluidTank steamTank;
	private final IFluidHandler boilerHandler;
	private LazyOptional<IFluidHandler> boilerCapability = LazyOptional.empty();

	private boolean hasComponent;
	private boolean superheated;
	private double pending;
	@Getter
	private int superheatedBurners;
	private int normalBurners;
	/**
	 * -- GETTER --
	 *
	 * @return 当前等级, 0 表示不产汽; 取值 0~18, 允许小数, 护目镜向下取整显示
	 */
	@Getter
	private double boilerLevel;
	private int sampledSize;
	private float gauge;
	private float previousGauge;

	public SteamBoilerBlockEntity(BlockEntityType<?> type, BlockPos pos, BlockState state) {
		super(type, pos, state);
		window = false;
		steamTank = new SteamTank(spec().getCapacity(), this::onSteamChanged);
		boilerHandler = new SteamBoilerTankHandler(this);
	}

	/**
	 * 槽 0 的水罐: 只接受水, 容量由锅炉自身的方块参数决定, 与原版储罐的容量配置无关.
	 */
	@Override
	protected SmartFluidTank createInventory() {
		return new WaterTank(spec().getCapacity(), this::onFluidStackChanged);
	}

	@Override
	public void tick() {
		super.tick();
		if (level == null) {
			return;
		}
		if (level.isClientSide()) {
			tickGauge();
			return;
		}
		if (!isController()) {
			return;
		}
		if (!isMultiBlock()) {
			tickLegacyProduction();
			return;
		}
		if (level.getGameTime() % HEAT_SAMPLE_RATE == 0) {
			updateHeatLevel();
		}
		tickProduction();
	}

	@Override
	public void applyFluidTankSize(int blocks) {
		int capacity = Math.max(0, blocks) * spec().getCapacity();
		tankInventory.setCapacity(capacity);
		steamTank.setCapacity(capacity);
		discardOverflow(tankInventory);
		discardOverflow(steamTank);
		forceFluidLevelUpdate = true;
	}

	/**
	 * 原版储罐在读档时会把容量按它自己的配置重算, 这里读完后立刻按锅炉容量修正并重读水罐,
	 * 否则容量较大的锅炉存档在读取时会被截断.
	 */
	@Override
	protected void read(CompoundTag compound, boolean clientPacket) {
		CompoundTag tankContent = compound.getCompound(NBT_TANK_CONTENT);
		super.read(compound, clientPacket);
		applyFluidTankSize(getTotalTankSize());
		if (!tankContent.isEmpty()) {
			tankInventory.readFromNBT(tankContent);
		}
		if (compound.contains(NBT_STEAM_TANK)) {
			steamTank.readFromNBT(compound.getCompound(NBT_STEAM_TANK));
		}
		hasComponent = compound.getBoolean(NBT_COMPONENT);
		superheated = compound.getBoolean(NBT_SUPERHEATED);
		pending = compound.getDouble(NBT_PENDING);
		boilerLevel = compound.getDouble(NBT_LEVEL);
		superheatedBurners = compound.getInt(NBT_BURNERS);
		normalBurners = compound.getInt(NBT_NORMAL_BURNERS);
		refreshBoilerCapability();
	}

	/**
	 * 结构数据只由控制器写入, 与父类处理尺寸和水罐的口径一致.
	 */
	@Override
	public void write(CompoundTag compound, boolean clientPacket) {
		super.write(compound, clientPacket);
		if (!isController()) {
			return;
		}
		compound.put(NBT_STEAM_TANK, steamTank.writeToNBT(new CompoundTag()));
		compound.putBoolean(NBT_COMPONENT, hasComponent);
		compound.putBoolean(NBT_SUPERHEATED, superheated);
		compound.putDouble(NBT_PENDING, pending);
		compound.putDouble(NBT_LEVEL, boilerLevel);
		compound.putInt(NBT_BURNERS, superheatedBurners);
		compound.putInt(NBT_NORMAL_BURNERS, normalBurners);
	}

	/**
	 * 原版锅炉只认引擎激活, 本锅炉结构变化后刷新热量等级并逐格重建流体能力.
	 */
	@Override
	public void updateBoilerState() {
		if (!isController()) {
			return;
		}
		updateHeatLevel();
		refreshStructureCapabilities();
	}

	/**
	 * 逐格重建结构内的流体能力, 父类那次刷新只动它自己的字段.
	 */
	private void refreshStructureCapabilities() {
		if (level == null || level.isClientSide()) {
			return;
		}
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				for (int z = 0; z < width; z++) {
					if (!(level.getBlockEntity(worldPosition.offset(x, y, z)) instanceof SteamBoilerBlockEntity boiler)) {
						continue;
					}
					boiler.refreshBoilerCapability();
				}
			}
		}
	}

	/**
	 * 结构成形时立刻重建本格能力, 让非控制器格改为指向控制器.
	 */
	@Override
	public void setController(BlockPos pos) {
		super.setController(pos);
		refreshBoilerCapability();
	}

	/**
	 * 结构分裂时父类只清自己的字段, 这里跟着重建, 否则能力仍指向旧的控制器.
	 */
	@Override
	public void removeController(boolean keepFluids) {
		super.removeController(keepFluids);
		refreshBoilerCapability();
	}

	/**
	 * 结构尺寸或连通性变化后重建本格能力, 方块状态与锅炉数据交给父类.
	 */
	@Override
	public void notifyMultiUpdated() {
		super.notifyMultiUpdated();
		refreshBoilerCapability();
	}

	/**
	 * 结构里任何一个方块对外都暴露控制器的那一份双槽处理器, 否则贴着非控制器格的管道取不到蒸汽.
	 */
	@Override
	public <T> @NotNull LazyOptional<T> getCapability(@NotNull Capability<T> capability, @Nullable Direction side) {
		if (capability != ForgeCapabilities.FLUID_HANDLER) {
			return super.getCapability(capability, side);
		}
		if (!boilerCapability.isPresent()) {
			refreshBoilerCapability();
		}
		return boilerCapability.cast();
	}

	/**
	 * 重建对外的双槽能力, 解析过的懒加载不会再问一次控制器是谁.
	 */
	private void refreshBoilerCapability() {
		LazyOptional<IFluidHandler> previous = boilerCapability;
		boilerCapability = LazyOptional.of(this::getBoilerHandler);
		if (!previous.isPresent()) {
			return;
		}
		previous.invalidate();
	}

	@Override
	public void invalidate() {
		boilerCapability.invalidate();
		boilerCapability = LazyOptional.empty();
		super.invalidate();
	}

	public IFluidHandler getBoilerHandler() {
		SteamBoilerBlockEntity controller = getControllerBoiler();
		if (controller == null || controller == this) {
			return boilerHandler;
		}
		return controller.boilerHandler;
	}

	public SmartFluidTank getWaterTank() {
		return tankInventory instanceof SmartFluidTank tank ? tank : null;
	}

	public boolean hasComponent() {
		return hasComponent;
	}

	public void setComponent(boolean component) {
		hasComponent = component;
		setChanged();
		sendData();
	}

	public boolean isSuperheatedOutput() {
		return superheated;
	}

	/**
	 * @return 当前每 tick 的产汽量, 同时也是每 tick 的耗水量
	 */
	public double getProductionRate() {
		if (isMultiBlock()) {
			return boilerLevel * spec().getLargeProduction();
		}

		double production = spec().getProduction() * getLegacyEfficiency();
		if (superheated) {
			production *= SteamBoilerConfig.getSuperheatedProductionMultiplier(getLegacyHeatPercent());
		}
		return production;
	}

	/**
	 * 方块自身携带的机器参数, 由注册链注入; 结构里的每一格方块都能读到同一份.
	 */
	private SteamEngineSpec spec() {
		return ((ISteamEngineBlock) getBlockState().getBlock()).getEngineSpec();
	}

	private void onSteamChanged(FluidStack stack) {
		setChanged();
	}

	/**
	 * 宽度不到 2 的锅炉没有拼成结构, 沿用改造前的单块运行方式: 只看正下方一台热源,
	 * 按热量百分比分档取效率, 过热燃料直接产出过热蒸汽.
	 */
	private boolean isMultiBlock() {
		return width >= MIN_WIDTH;
	}

	/**
	 * 仪表盘指针的取值: 0 表示空位, 1 表示满级, 仅客户端插值使用.
	 */
	public float getGaugeValue(float partialTicks) {
		return Mth.lerp(partialTicks, previousGauge, gauge);
	}

	private float getGaugeTarget() {
		if (!isMultiBlock()) {
			return 0.0F;
		}
		return (float) Mth.clamp(boilerLevel / MAX_LEVEL, 0.0D, 1.0D);
	}

	private void tickGauge() {
		previousGauge = gauge;
		gauge += (getGaugeTarget() - gauge) * GAUGE_LERP;
	}

	@Nullable
	private IHeatSource getHeatSource() {
		if (level == null) {
			return null;
		}
		BlockEntity below = level.getBlockEntity(worldPosition.below());
		if (below instanceof IHeatSource source) {
			return source;
		}
		return null;
	}

	/**
	 * @return 正下方热源的热量百分比, 过热状态下会超过 100
	 */
	private double getLegacyHeatPercent() {
		IHeatSource source = getHeatSource();
		if (source == null) {
			return 0.0D;
		}

		double maxHeat = source.getMaxHeat();
		if (maxHeat <= 0.0D) {
			return 0.0D;
		}

		return source.getHeat() / maxHeat * 100.0D;
	}

	private boolean isLegacySuperheated() {
		IHeatSource source = getHeatSource();
		return source != null && source.isSuperheated();
	}

	private double getLegacyEfficiency() {
		IHeatSource source = getHeatSource();
		if (source == null) {
			return 0.0D;
		}

		return SteamBoilerConfig.getEfficiency(source.getHeatRatio() * 100.0D);
	}

	/**
	 * 单块时的产汽路径, 与多块结构共用两个槽与同一个余额字段.
	 */
	private void tickLegacyProduction() {
		double efficiency = getLegacyEfficiency();
		double production = spec().getProduction();

		boolean wantSuperheated = efficiency > 0.0D && production > 0.0D && isLegacySuperheated();
		if (wantSuperheated != superheated) {
			superheated = wantSuperheated;
			pending = 0.0D;
			setChanged();
			sendData();
		}

		if (efficiency <= 0.0D || production <= 0.0D) {
			pending = 0.0D;
			return;
		}

		if (wantSuperheated) {
			clearNormalSteamFromOutput();
		}

		double produced = production * efficiency;
		if (wantSuperheated) {
			// 过热蒸汽价值更高, 产率按热量落在过热区间里的位置打折
			produced *= SteamBoilerConfig.getSuperheatedProductionMultiplier(getLegacyHeatPercent());
		}
		pending += produced;

		int requested = (int) Math.floor(pending);
		if (requested <= 0) {
			return;
		}

		FluidStack target = getOutputSteam(requested);
		if (target.isEmpty()) {
			pending = 0.0D;
			return;
		}

		int drained = tankInventory.drain(requested, IFluidHandler.FluidAction.SIMULATE).getAmount();
		int accepted = steamTank.fill(target, IFluidHandler.FluidAction.SIMULATE);
		int producible = Math.min(drained, accepted);
		if (producible <= 0) {
			if (outputHoldsOtherSteam(wantSuperheated)) {
				// 蒸汽槽压着另一种蒸汽时既不进也不出, 这一 tick 的水照常烧掉
				tankInventory.drain(drained, IFluidHandler.FluidAction.EXECUTE);
				pending = 0.0D;
				return;
			}
			pending = Math.min(pending, produced);
			return;
		}

		tankInventory.drain(producible, IFluidHandler.FluidAction.EXECUTE);
		steamTank.fill(new FluidStack(target.getFluid(), producible), IFluidHandler.FluidAction.EXECUTE);
		pending -= producible;
	}

	/**
	 * @return 蒸汽槽里是否正压着与本次产出不同的另一种蒸汽
	 */
	private boolean outputHoldsOtherSteam(boolean superheatedProduction) {
		FluidStack stored = steamTank.getFluid();
		if (stored.isEmpty()) {
			return false;
		}

		FluidStack expected = SteamConfig.getOutputSteam(stored.getAmount(), superheatedProduction);
		return !expected.isEmpty() && stored.getFluid() != expected.getFluid();
	}

	/**
	 * 转入过热产出前清掉蒸汽槽里的普通蒸汽, 销毁还是就地转换由配置决定.
	 */
	private void clearNormalSteamFromOutput() {
		FluidStack stored = steamTank.getFluid();
		if (stored.isEmpty()) {
			return;
		}

		FluidStack superheatedSteam = SteamConfig.getOutputSteam(stored.getAmount(), true);
		if (superheatedSteam.isEmpty() || stored.getFluid() == superheatedSteam.getFluid()) {
			return;
		}

		if (SteamConfig.DO_OVERHEATED_STEAM_REPLACE.get()) {
			steamTank.setFluid(superheatedSteam);
			setChanged();
			return;
		}
		steamTank.drain(stored.getAmount(), IFluidHandler.FluidAction.EXECUTE);
	}

	/**
	 * 统计结构正下方一层的热源, 只有过热级 (蓝火) 记正分, 其余热源与空位一样不参与计算.
	 * 热量等级取自 Create 的热源注册表, 因此流体, 电动一类的改造燃烧室同样生效.
	 */
	private void updateHeatLevel() {
		int hot = 0;
		int normal = 0;
		if (width >= MIN_WIDTH) {
			BlockPos base = worldPosition.below();
			for (int x = 0; x < width; x++) {
				for (int z = 0; z < width; z++) {
					if (isSuperheatedHeat(base.offset(x, 0, z))) {
						hot++;
					}
				}
			}
		}

		int size = getTotalTankSize();
		if (hot == superheatedBurners && normal == normalBurners && size == sampledSize) {
			return;
		}

		superheatedBurners = hot;
		normalBurners = normal;
		sampledSize = size;
		boilerLevel = calculateLevel(hot, normal);
		setChanged();
		sendData();
	}

	/**
	 * 该格是否为过热级热源. 未向 Create 注册热源的方块回退到自身的 heatLevel 属性.
	 */
	private boolean isSuperheatedHeat(BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		float heat = BoilerHeater.findHeat(level, pos, state);
		if (heat >= 0.0F) {
			return heat >= SUPERHEATED_HEAT;
		}
		return BlazeBurnerBlock.getHeatLevelOf(state) == BlazeBurnerBlock.HeatLevel.SEETHING;
	}

	/**
	 * 至少一台过热级热源才开工; 等级再受方块数限制.
	 */
	private double calculateLevel(int hot, int normal) {
		if (hot <= 0) {
			return 0.0D;
		}

		double heat = hot * 2.0D - normal;
		if (heat <= 0.0D) {
			return 0.0D;
		}

		double bySize = getTotalTankSize() / BLOCKS_PER_LEVEL;
		return Math.min(Math.min(heat, bySize), MAX_LEVEL);
	}

	/**
	 * 每 tick 把等级换算成蒸汽, 并按 1:1 扣水; 蒸汽槽放不下时只保留一个 tick 的余额.
	 */
	private void tickProduction() {
		if (boilerLevel <= 0.0D) {
			pending = 0.0D;
			return;
		}

		boolean wantSuperheated = hasComponent && superheatedBurners > 0;
		if (wantSuperheated != superheated) {
			// 两种蒸汽共用同一个槽, 切换产出时余额从 0 重新累计
			superheated = wantSuperheated;
			pending = 0.0D;
			setChanged();
			sendData();
		}

		double produced = getProductionRate();
		pending += produced;

		int requested = (int) Math.floor(pending);
		if (requested <= 0) {
			return;
		}

		FluidStack water = tankInventory.getFluid();
		int room = steamTank.getCapacity() - steamTank.getFluidAmount();
		if (water.isEmpty() || room <= 0) {
			pending = Math.min(pending, produced);
			return;
		}

		FluidStack target = getOutputSteam(requested);
		if (target.isEmpty()) {
			pending = 0.0D;
			return;
		}

		replaceOtherSteam(target);

		int accepted = steamTank.fill(target, IFluidHandler.FluidAction.SIMULATE);
		int usable = Math.min(Math.min(accepted, room), water.getAmount());
		if (usable <= 0) {
			pending = Math.min(pending, produced);
			return;
		}

		tankInventory.drain(usable, IFluidHandler.FluidAction.EXECUTE);
		steamTank.fill(new FluidStack(target.getFluid(), usable), IFluidHandler.FluidAction.EXECUTE);
		pending -= usable;
	}

	/**
	 * 蒸汽槽是单流体容器, 压着另一种蒸汽时按配置销毁或就地转换, 两种方式都不额外消耗水.
	 */
	private void replaceOtherSteam(FluidStack target) {
		FluidStack stored = steamTank.getFluid();
		if (stored.isEmpty() || stored.getFluid() == target.getFluid()) {
			return;
		}

		if (SteamConfig.DO_OVERHEATED_STEAM_REPLACE.get()) {
			steamTank.setFluid(new FluidStack(target.getFluid(), stored.getAmount()));
			setChanged();
			return;
		}

		steamTank.drain(stored.getAmount(), IFluidHandler.FluidAction.EXECUTE);
	}

	/**
	 * 按当前是否过热取配置里的输出流体, 配置未指定该流体时返回空栈, 调用方据此停机.
	 */
	private FluidStack getOutputSteam(int amount) {
		return SteamConfig.getOutputSteam(amount, superheated);
	}

	private static void discardOverflow(FluidTank tank) {
		int overflow = tank.getFluidAmount() - tank.getCapacity();
		if (overflow <= 0) {
			return;
		}
		tank.drain(overflow, IFluidHandler.FluidAction.EXECUTE);
	}

	public static boolean isSteamStack(FluidStack stack) {
		if (stack.isEmpty()) {
			return false;
		}

		return stack.getFluid().defaultFluidState().is(SlFluidTags.STEAM)
				|| stack.getFluid().defaultFluidState().is(SlFluidTags.SUPERHEATED_STEAM);
	}

	/**
	 * @return 结构控制器, 未成形或控制器不是本模组锅炉时返回 null
	 */
	public SteamBoilerBlockEntity getControllerBoiler() {
		FluidTankBlockEntity controller = getControllerBE();
		if (controller instanceof SteamBoilerBlockEntity boiler) {
			return boiler;
		}
		return null;
	}

	@Override
	public boolean addToGoggleTooltip(List<Component> tooltip, boolean isPlayerSneaking) {
		SlLang.lang()
				.add(Component.translatable(getBlockState().getBlock().getDescriptionId()))
				.style(ChatFormatting.GRAY)
				.forGoggles(tooltip);

		SteamBoilerBlockEntity boiler = getControllerBoiler();
		if (boiler == null) {
			return true;
		}

		if (!boiler.isMultiBlock()) {
			appendLegacyTooltip(tooltip, boiler);
			return true;
		}

		goggleLine(tooltip, SlTranKeys.GOGGLE_STEAM_BOILER_SIZE,
				Component.literal(boiler.width + " x " + boiler.width + " x " + boiler.height)
						.withStyle(ChatFormatting.AQUA));
		goggleLine(tooltip, SlTranKeys.GOGGLE_STEAM_BOILER_LEVEL,
				Component.literal((int) Math.floor(boiler.boilerLevel) + " / " + (int) MAX_LEVEL)
						.withStyle(boiler.boilerLevel > 0.0D ? ChatFormatting.GOLD : ChatFormatting.DARK_GRAY));
		goggleLine(tooltip, SlTranKeys.GOGGLE_BOILER_STEAM_OUTPUT_RATE,
				Component.literal(formatNumber(boiler.getProductionRate()) + " mB/t")
						.withStyle(boiler.getProductionRate() > 0.0D ? ChatFormatting.AQUA : ChatFormatting.DARK_GRAY));
		goggleLine(tooltip, SlTranKeys.GOGGLE_BOILER_WATER_STORED,
				Component.literal(boiler.tankInventory.getFluidAmount() + " / " + boiler.tankInventory.getCapacity() + " mB")
						.withStyle(ChatFormatting.AQUA));
		goggleLine(tooltip, SlTranKeys.GOGGLE_STEAM_BOILER_STEAM,
				Component.literal(boiler.steamTank.getFluidAmount() + " / " + boiler.steamTank.getCapacity() + " mB")
						.withStyle(ChatFormatting.AQUA));
		goggleLine(tooltip, SlTranKeys.GOGGLE_STEAM_BOILER_SUPERHEATED,
				SlLang.translateDirect(boiler.hasComponent
								? SlTranKeys.GOGGLE_STEAM_BOILER_SUPERHEATED_YES
								: SlTranKeys.GOGGLE_STEAM_BOILER_SUPERHEATED_NO)
						.withStyle(boiler.hasComponent ? ChatFormatting.GOLD : ChatFormatting.DARK_GRAY));

		return true;
	}

	/**
	 * 单块锅炉的护目镜信息与改造前一致: 一台热源, 热量分档效率, 过热由热源自身判定.
	 */
	private static void appendLegacyTooltip(List<Component> tooltip, SteamBoilerBlockEntity boiler) {
		IHeatSource source = boiler.getHeatSource();
		if (source == null) {
			SlLang.translate(SlTranKeys.GOGGLE_STEAM_BOILER_NO_BURNER)
					.style(ChatFormatting.RED)
					.forGoggles(tooltip, 1);
		}

		double efficiency = boiler.getLegacyEfficiency();
		double superheatedBonus = boiler.isLegacySuperheated()
				? SteamBoilerConfig.getSuperheatedProductionMultiplier(boiler.getLegacyHeatPercent())
				: 1.0D;
		double production = boiler.spec().getProduction() * efficiency * superheatedBonus;

		goggleLine(tooltip, SlTranKeys.GOGGLE_BOILER_STEAM_OUTPUT_RATE,
				Component.literal(formatNumber(production) + " mB/t")
						.withStyle(production > 0.0D ? ChatFormatting.AQUA : ChatFormatting.DARK_GRAY));
		goggleLine(tooltip, SlTranKeys.GOGGLE_BOILER_WATER_STORED,
				Component.literal(boiler.tankInventory.getFluidAmount() + " / " + boiler.tankInventory.getCapacity() + " mB")
						.withStyle(ChatFormatting.AQUA));
		goggleLine(tooltip, SlTranKeys.GOGGLE_STEAM_BOILER_STEAM,
				Component.literal(boiler.steamTank.getFluidAmount() + " / " + boiler.steamTank.getCapacity() + " mB")
						.withStyle(ChatFormatting.AQUA));
		goggleLine(tooltip, SlTranKeys.GOGGLE_STEAM_BOILER_HEAT,
				Component.literal(Math.round(boiler.getLegacyHeatPercent()) + "%")
						.withStyle(boiler.getLegacyHeatPercent() > 0.0D ? ChatFormatting.GOLD : ChatFormatting.DARK_GRAY));
		goggleLine(tooltip, SlTranKeys.GOGGLE_STEAM_BOILER_EFFICIENCY,
				Component.literal(Math.round(efficiency * 100.0D) + "%")
						.withStyle(efficiency > 0.0D ? ChatFormatting.GREEN : ChatFormatting.DARK_GRAY));
		goggleLine(tooltip, SlTranKeys.GOGGLE_STEAM_BOILER_SUPERHEATED,
				SlLang.translateDirect(boiler.isLegacySuperheated()
								? SlTranKeys.GOGGLE_STEAM_BOILER_SUPERHEATED_YES
								: SlTranKeys.GOGGLE_STEAM_BOILER_SUPERHEATED_NO)
						.withStyle(boiler.isLegacySuperheated() ? ChatFormatting.GOLD : ChatFormatting.DARK_GRAY));
	}

	private static void goggleLine(List<Component> tooltip, String langKey, Component value) {
		SlLang.translate(langKey)
				.style(ChatFormatting.GRAY)
				.text(ChatFormatting.DARK_GRAY, ": ")
				.add(value)
				.forGoggles(tooltip, 1);
	}

	private static String formatNumber(double value) {
		return String.format(Locale.ROOT, "%.1f", value);
	}
}

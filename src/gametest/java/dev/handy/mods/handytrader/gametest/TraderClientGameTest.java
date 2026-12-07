package dev.handy.mods.handytrader.gametest;

import com.mojang.blaze3d.platform.InputConstants;
import dev.handy.mods.handytrader.client.TradeFavorites;
import dev.handy.mods.handytrader.client.TradeHash;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.inventory.MerchantScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * End-to-end check of the trade screen hooks on a real client: favorites sort to the top,
 * the server still gets the right trade after the reorder, and shift-click bulk trading works.
 */
public class TraderClientGameTest implements FabricClientGameTest {

	@Override
	public void runTest(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder().create()) {
			world.getConnection().waitForChunksRender();

			BlockPos playerPos = context.computeOnClient(mc -> mc.player.blockPosition());
			BlockPos villagerPos = playerPos.east(2);
			world.getServer().runCommand("time set day");
			world.getServer().runCommand("gamemode survival @a");
			world.getServer().runCommand("summon minecraft:villager %d %d %d {NoAI:1b,Tags:[\"ht\"]}"
					.formatted(villagerPos.getX(), villagerPos.getY(), villagerPos.getZ()));
			world.getServer().runOnServer(server -> {
				ServerLevel level = server.overworld();
				Villager v = level.getEntitiesOfClass(Villager.class, new AABB(villagerPos).inflate(4)).getFirst();
				v.setVillagerData(v.getVillagerData()
						.withProfession(server.registryAccess(), VillagerProfession.FARMER)
						.withLevel(2));
				MerchantOffers offers = new MerchantOffers();
				offers.add(offer(Items.BREAD, 1));
				offers.add(offer(Items.APPLE, 2));
				offers.add(offer(Items.CARROT, 3));
				v.setOffers(offers);
			});
			world.getServer().runCommand("give @a minecraft:emerald 10");

			context.getInput().lookAt(villagerPos.above());
			context.waitFor(mc -> mc.crosshairPickEntity instanceof Villager);
			context.getInput().pressKey(options -> options.keyUse);
			context.waitForScreen(MerchantScreen.class);
			context.waitFor(mc -> offers(mc).size() == 3 && tradeButtons(mc).size() == 3);
			check(results(context).equals(List.of(Items.BREAD, Items.APPLE, Items.CARROT)),
					"initial order should be the server's, was " + results(context));
			context.takeScreenshot("handytrader-1-opened");

			UUID villager = context.computeOnClient(mc -> mc.crosshairPickEntity.getUUID());
			String carrotHash = context.computeOnClient(mc -> TradeHash.hash(offers(mc).get(2)));
			check(!TradeFavorites.isFavorite(villager, carrotHash), "carrot trade must not start as a favorite");

			// Click the bookmark corner of the third trade (carrot): it becomes a favorite and moves to the top.
			click(context, 2, 3, 3, 0);
			context.waitTick();
			check(TradeFavorites.isFavorite(villager, carrotHash), "corner click should favorite the carrot trade");
			context.waitFor(mc -> tradeButtons(mc).size() == 3);
			check(results(context).equals(List.of(Items.CARROT, Items.BREAD, Items.APPLE)),
					"favorite should sort to the top, order was " + results(context));
			context.getInput().setCursorPos(0, 0);
			context.takeScreenshot("handytrader-2-favorited");

			// Shift-click the favorite (now row 0): bulk-trades carrots for 3 emeralds each until the 10 run out.
			// Getting carrots (not bread) also proves the select-trade index is remapped to server order.
			click(context, 0, 60, 10, InputConstants.MOD_SHIFT);
			world.getConnection().waitForServerboundPackets();
			world.getConnection().waitForClientboundPackets();
			context.waitTicks(5);
			int carrots = count(context, Items.CARROT);
			int bread = count(context, Items.BREAD);
			// The last emerald is auto-filled into the payment slot when the 4th trade can't be afforded.
			int emeralds = count(context, Items.EMERALD) + context.computeOnClient(mc -> {
				MerchantMenu menu = (MerchantMenu) ((MerchantScreen) mc.gui.screen()).getMenu();
				return menu.getSlot(0).getItem().getCount() + menu.getSlot(1).getItem().getCount();
			});
			context.takeScreenshot("handytrader-3-bulk-traded");
			check(bread == 0, "bulk trade bought the wrong trade (bread=" + bread + ")");
			check(carrots == 3 && emeralds == 1,
					"expected 3 carrots and 1 emerald left, got carrots=" + carrots + " emeralds=" + emeralds);

			// Un-favorite again: original order returns.
			click(context, 0, 3, 3, 0);
			context.waitFor(mc -> tradeButtons(mc).size() == 3);
			check(!TradeFavorites.isFavorite(villager, carrotHash), "second corner click should un-favorite");
			check(results(context).equals(List.of(Items.BREAD, Items.APPLE, Items.CARROT)),
					"order should return to the server's, was " + results(context));

			context.setScreen(() -> null);
		}
	}

	private static MerchantOffer offer(Item result, int emeralds) {
		return new MerchantOffer(new ItemCost(Items.EMERALD, emeralds), new ItemStack(result), 100, 1, 0.05F);
	}

	private static MerchantOffers offers(Minecraft mc) {
		return ((MerchantMenu) ((MerchantScreen) mc.gui.screen()).getMenu()).getOffers();
	}

	private static List<Item> results(ClientGameTestContext context) {
		return context.computeOnClient(mc -> offers(mc).stream().map(o -> o.getResult().getItem()).toList());
	}

	private static int count(ClientGameTestContext context, Item item) {
		return context.computeOnClient(mc -> mc.player.getInventory().countItem(item));
	}

	/** The trade buttons, in list order, found the same way the mixin finds them. */
	private static List<AbstractWidget> tradeButtons(Minecraft mc) {
		List<AbstractWidget> out = new ArrayList<>();
		if (!(mc.gui.screen() instanceof MerchantScreen screen)) return out;
		for (GuiEventListener child : screen.children()) {
			if (child instanceof ContainerEventHandler container && !(child instanceof Button)) {
				for (GuiEventListener inner : container.children()) {
					if (inner instanceof Button b) out.add(b);
				}
			}
		}
		return out;
	}

	/** Left-click at an offset inside trade button {@code row}, the way the screen receives it. */
	private static void click(ClientGameTestContext context, int row, int dx, int dy, int modifiers) {
		context.runOnClient(mc -> {
			AbstractWidget b = tradeButtons(mc).get(row);
			MouseButtonEvent event = new MouseButtonEvent(b.getX() + dx, b.getY() + dy,
					new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, modifiers));
			mc.gui.screen().mouseClicked(event, false);
		});
	}

	private static void check(boolean ok, String message) {
		if (!ok) throw new AssertionError(message);
	}
}

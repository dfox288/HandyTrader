package dev.handy.mods.handytrader.client.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.MerchantScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import dev.handy.mods.handytrader.client.TradeFavorites;
import dev.handy.mods.handytrader.client.TradeHash;
import dev.handy.mods.handytrader.config.HandyTraderConfig;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;

import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Mixin(MerchantScreen.class)
public abstract class MerchantScreenMixin extends AbstractContainerScreen<MerchantMenu> {

	/** Index (in the client's, i.e. our sorted, offer list) of the selected trade. */
	@Shadow private int selectedOfferIndex;
	/** Scroll area holding one button per trade, rebuilt by {@code tradesChanged()}. */
	@Shadow private @Nullable ScrollableLayout tradeArea;

	/**
	 * Vanilla's trade-selection routine: sets the selection hint, auto-fills the payment
	 * slots from the player's inventory via {@code tryMoveItems(index)}, and sends the
	 * select-trade packet (which our {@link #handytrader$remapSelectTradeIndex} remaps from
	 * sorted back to server order). Shadowed so the bulk-trade loop can reuse it.
	 */
	@Shadow private void selectTrade(int index) { throw new AssertionError(); }

	/** Rebuilds the trade buttons from {@code menu.getOffers()}; vanilla runs it on every offer update. */
	@Shadow private void tradesChanged() { throw new AssertionError(); }

	/** Result slot index in {@link MerchantMenu} (PAYMENT1=0, PAYMENT2=1, RESULT=2). */
	@Unique private static final int RESULT_SLOT = 2;
	@Unique private UUID handytrader$villagerUUID;
	/** Maps sorted index -> original server index. Null when no reordering active. */
	@Unique private int[] handytrader$sortedToActual;
	/** Snapshot of the server's original offer order, captured before first sort. */
	@Unique private List<MerchantOffer> handytrader$originalOffers;
	/** Tracks the MerchantOffers reference to detect server-side replacements (restock/level-up). */
	@Unique private MerchantOffers handytrader$lastKnownOffers;
	/** The trade buttons in offer order (button i shows offer i), captured after each rebuild. */
	@Unique private final List<AbstractWidget> handytrader$tradeButtons = new ArrayList<>();

	@Unique private static final int BOOKMARK_SIZE = 7;
	@Unique private static final int BOOKMARK_INSET = 1;

	@Unique
	private record BookmarkPalette(int fill, int highlight, int shadow) {}

	@Unique private static final BookmarkPalette STAR_NORMAL =
			new BookmarkPalette(0xFFDAA520, 0xFFFFD700, 0xFF8B6914);
	@Unique private static final BookmarkPalette STAR_HOVER =
			new BookmarkPalette(0xFFFFE850, 0xFFFFFF80, 0xFFC89020);
	@Unique private static final BookmarkPalette EMPTY_HOVER =
			new BookmarkPalette(0x50FFD700, 0x70FFE850, 0x50B8860B);

	protected MerchantScreenMixin(MerchantMenu menu, Inventory playerInventory, Component title) {
		super(menu, playerInventory, title);
	}

	// 26.4's MerchantScreen no longer declares init(), and Mixin only resolves methods the
	// target declares, so capture the villager when the screen is constructed instead.
	@Inject(method = "<init>", at = @At("TAIL"))
	private void handytrader$captureVillager(MerchantMenu menu, Inventory inventory, Component title,
											  CallbackInfo ci) {
		Entity target = Minecraft.getInstance().crosshairPickEntity;
		if (target != null) {
			this.handytrader$villagerUUID = target.getUUID();
		}
		this.handytrader$originalOffers = null;
		this.handytrader$lastKnownOffers = null;
	}

	// -- Sort favorites to top --
	//
	// 26.4 rebuilds the trade buttons in tradesChanged(), which vanilla runs whenever the
	// server sends offers (screen open, after a trade, restock, level-up). Sorting the live
	// offer list at its HEAD means the buttons are built in favorites-first order. A bookmark
	// toggle calls tradesChanged() itself to re-sort.
	@Inject(method = "tradesChanged()V", at = @At("HEAD"))
	private void handytrader$sortOffers(CallbackInfo ci) {
		// Detect server-side offer replacement (restock, level-up, etc.)
		MerchantOffers currentOffers = this.menu.getOffers();
		if (currentOffers != handytrader$lastKnownOffers) {
			handytrader$originalOffers = null;
		}
		handytrader$lastKnownOffers = currentOffers;

		// On a re-sort (bookmark toggle or offer refresh), track which actual trade
		// was selected so we can preserve the selection across the reorder.
		boolean isResort = handytrader$sortedToActual != null;
		int oldActualIndex = -1;
		if (isResort && selectedOfferIndex >= 0 && selectedOfferIndex < handytrader$sortedToActual.length) {
			oldActualIndex = handytrader$sortedToActual[selectedOfferIndex];
		}

		// Capture the server's original order on first sort (or after server refresh).
		if (handytrader$originalOffers == null || handytrader$originalOffers.size() != currentOffers.size()) {
			handytrader$originalOffers = new ArrayList<>(currentOffers);
		}

		SortMapping mapping = handytrader$computeSortMapping();
		handytrader$applyMapping(currentOffers, mapping);

		if (isResort && oldActualIndex >= 0) {
			// Find where the previously selected trade moved in the new sort order
			if (mapping.sortedToActual() != null) {
				for (int i = 0; i < mapping.sortedToActual().length; i++) {
					if (mapping.sortedToActual()[i] == oldActualIndex) {
						selectedOfferIndex = i;
						break;
					}
				}
			} else {
				// No favorites — offers restored to original order
				selectedOfferIndex = oldActualIndex;
			}
			// Keep the container's selection hint in step so the result slot stays correct.
			// Do NOT call selectTrade() here — it sends a packet and moves items.
			this.menu.setSelectionHint(selectedOfferIndex);
		}
	}

	/** Remember the freshly built trade buttons (in offer order) for hit-testing and drawing. */
	@Inject(method = "tradesChanged()V", at = @At("TAIL"))
	private void handytrader$captureButtons(CallbackInfo ci) {
		handytrader$tradeButtons.clear();
		if (tradeArea == null) return;
		tradeArea.visitChildren(element -> {
			if (element instanceof ContainerEventHandler container) {
				for (GuiEventListener child : container.children()) {
					if (child instanceof Button button) handytrader$tradeButtons.add(button);
				}
			}
		});
	}

	/**
	 * Index of the trade whose button is under the cursor and inside the visible part of the
	 * scroll area, or -1.
	 */
	@Unique
	private int handytrader$buttonAt(double mouseX, double mouseY) {
		if (tradeArea == null) return -1;
		if (mouseX < tradeArea.getX() || mouseX >= tradeArea.getX() + tradeArea.getWidth()
				|| mouseY < tradeArea.getY() || mouseY >= tradeArea.getY() + tradeArea.getHeight()) {
			return -1;
		}
		int n = Math.min(handytrader$tradeButtons.size(), this.menu.getOffers().size());
		for (int i = 0; i < n; i++) {
			AbstractWidget b = handytrader$tradeButtons.get(i);
			if (mouseX >= b.getX() && mouseX < b.getX() + b.getWidth()
					&& mouseY >= b.getY() && mouseY < b.getY() + b.getHeight()) {
				return i;
			}
		}
		return -1;
	}

	@Unique
	private static boolean handytrader$inCorner(AbstractWidget b, double mouseX, double mouseY) {
		int hitSize = BOOKMARK_SIZE + BOOKMARK_INSET + 1;
		return mouseX >= b.getX() && mouseX < b.getX() + hitSize
				&& mouseY >= b.getY() && mouseY < b.getY() + hitSize;
	}

	/**
	 * Result of a sort decision. {@code sortedToActual} is the index map from
	 * sorted-client-order back to the server's original order, or {@code null} when
	 * the original order should be preserved (no villager, favorites disabled, no
	 * favorites set, or empty offers).
	 */
	@Unique
	private record SortMapping(int[] sortedToActual) {
		@Unique
		private static final SortMapping ORIGINAL_ORDER = new SortMapping(null);
	}

	/**
	 * Compute the sort mapping from {@code handytrader$originalOffers}. Pure with
	 * respect to the live offers list — only reads {@code originalOffers}, the
	 * villager UUID, the favorites store, and config; never mutates instance state.
	 */
	@Unique
	private SortMapping handytrader$computeSortMapping() {
		if (handytrader$originalOffers == null || handytrader$originalOffers.isEmpty()) {
			return SortMapping.ORIGINAL_ORDER;
		}
		if (handytrader$villagerUUID == null || !HandyTraderConfig.get().enableFavorites) {
			return SortMapping.ORIGINAL_ORDER;
		}

		int n = handytrader$originalOffers.size();
		List<Integer> favoriteIndices = new ArrayList<>();
		List<Integer> otherIndices = new ArrayList<>(n);
		for (int i = 0; i < n; i++) {
			MerchantOffer offer = handytrader$originalOffers.get(i);
			String hash = TradeHash.hash(offer);
			boolean isFav = TradeFavorites.isFavorite(handytrader$villagerUUID, hash);
			if (!isFav) {
				// Pre-2.1.0-beta.3 favorites were stored under a hashCode-based hash
				// that won't match the new SHA-1 form. If this villager has one,
				// rewrite it to the new format so the next session is clean.
				String legacy = TradeHash.legacyHash(offer);
				if (TradeFavorites.migrateLegacyHash(handytrader$villagerUUID, legacy, hash)) {
					isFav = true;
				}
			}
			if (isFav) {
				favoriteIndices.add(i);
			} else {
				otherIndices.add(i);
			}
		}
		if (favoriteIndices.isEmpty()) return SortMapping.ORIGINAL_ORDER;

		int[] sortedToActual = new int[n];
		int idx = 0;
		for (int i : favoriteIndices) sortedToActual[idx++] = i;
		for (int i : otherIndices) sortedToActual[idx++] = i;
		return new SortMapping(sortedToActual);
	}

	/** Apply a sort mapping to the live offers list and update the cached mapping field. */
	@Unique
	private void handytrader$applyMapping(MerchantOffers liveOffers, SortMapping mapping) {
		handytrader$sortedToActual = mapping.sortedToActual();
		liveOffers.clear();
		if (mapping.sortedToActual() == null) {
			liveOffers.addAll(handytrader$originalOffers);
		} else {
			for (int srcIdx : mapping.sortedToActual()) {
				liveOffers.add(handytrader$originalOffers.get(srcIdx));
			}
		}
	}

	/**
	 * Remap the trade index in the server-bound select-trade packet from sorted
	 * order back to the server's original order.
	 *
	 * This wraps only the {@code new ServerboundSelectTradePacket(index)} construction
	 * inside vanilla {@code selectTrade} via MixinExtras, rather than cancelling the
	 * whole method. The earlier full-method-replace ({@code @Inject} + {@code ci.cancel()})
	 * broke compatibility with mods that inject at the TAIL/RETURN of this method (postButtonClick before 26.4) —
	 * notably Villager Trading Plus (Easier Villager Trading), whose "trade all on click"
	 * runs at {@code @At("RETURN")} of this method. Cancelling at HEAD meant RETURN was
	 * never reached, so its one-click bulk trade silently fell back to vanilla behaviour
	 * (see issue #20).
	 *
	 * By only swapping the packet's index we let vanilla run to completion: setSelectionHint
	 * and tryMoveItems still receive the sorted index (correct for the reordered
	 * client offer list), the server receives the original index (correct trade selected),
	 * and downstream injectors fire normally.
	 *
	 * {@code @WrapOperation} is also a non-consuming injector, so other mods can wrap the
	 * same construction without conflicting. We previously hit a dead {@code @ModifyArg} on
	 * this same constructor; WrapOperation does not share that failure mode.
	 */
	@WrapOperation(
			method = "selectTrade(I)V",
			at = @At(value = "NEW", target = "(I)Lnet/minecraft/network/protocol/game/ServerboundSelectTradePacket;"))
	private ServerboundSelectTradePacket handytrader$remapSelectTradeIndex(
			int index, Operation<ServerboundSelectTradePacket> original) {
		if (handytrader$sortedToActual != null
				&& index >= 0 && index < handytrader$sortedToActual.length) {
			index = handytrader$sortedToActual[index];
		}
		return original.call(index);
	}

	// -- Render favorites overlay --

	@Inject(method = "extractContents(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V", at = @At("TAIL"))
	private void handytrader$renderFavorites(GuiGraphicsExtractor guiGraphics, CallbackInfo ci) {
		if (handytrader$villagerUUID == null) return;
		if (!HandyTraderConfig.get().enableFavorites) return;
		if (tradeArea == null) return;

		MerchantOffers offers = this.menu.getOffers();
		int n = Math.min(handytrader$tradeButtons.size(), offers.size());
		if (n == 0) return;

		int mouseX = guiGraphics.mouseX();
		int mouseY = guiGraphics.mouseY();
		int hovered = handytrader$buttonAt(mouseX, mouseY);

		// Buttons scroll; clip to the visible trade list like vanilla does.
		guiGraphics.enableScissor(tradeArea.getX(), tradeArea.getY(),
				tradeArea.getX() + tradeArea.getWidth(), tradeArea.getY() + tradeArea.getHeight());
		for (int i = 0; i < n; i++) {
			AbstractWidget b = handytrader$tradeButtons.get(i);
			if (b.getY() + b.getHeight() <= tradeArea.getY()
					|| b.getY() >= tradeArea.getY() + tradeArea.getHeight()) {
				continue;
			}
			boolean isFavorite = TradeFavorites.isFavorite(handytrader$villagerUUID, TradeHash.hash(offers.get(i)));
			boolean isCornerHovered = i == hovered && handytrader$inCorner(b, mouseX, mouseY);
			int cornerX = b.getX() + BOOKMARK_INSET;
			int cornerY = b.getY() + BOOKMARK_INSET + 1;

			if (isFavorite) {
				handytrader$drawBookmarkCorner(guiGraphics, cornerX, cornerY, isCornerHovered ? STAR_HOVER : STAR_NORMAL);
			} else if (isCornerHovered) {
				handytrader$drawBookmarkCorner(guiGraphics, cornerX, cornerY, EMPTY_HOVER);
			}
		}
		guiGraphics.disableScissor();
	}

	// -- Bookmark-corner hover tooltip (discoverability) --

	/**
	 * Show a hint when the cursor is over our bookmark corner: what a click does, and — for
	 * favorites — the otherwise-invisible shift-click bulk-trade gesture.
	 *
	 * This runs at {@code @At("HEAD")}, before the trade buttons set their item tooltips.
	 * The tooltip slot is first-wins, so ours wins on the corner and vanilla's trade-info
	 * tooltip stays intact everywhere else on the button.
	 */
	@Inject(method = "extractContents(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V", at = @At("HEAD"))
	private void handytrader$cornerTooltip(GuiGraphicsExtractor guiGraphics, CallbackInfo ci) {
		if (handytrader$villagerUUID == null) return;
		if (!HandyTraderConfig.get().enableFavorites) return;

		int mouseX = guiGraphics.mouseX();
		int mouseY = guiGraphics.mouseY();
		int i = handytrader$buttonAt(mouseX, mouseY);
		if (i < 0 || !handytrader$inCorner(handytrader$tradeButtons.get(i), mouseX, mouseY)) return;

		MerchantOffer offer = this.menu.getOffers().get(i);
		boolean isFavorite = TradeFavorites.isFavorite(handytrader$villagerUUID, TradeHash.hash(offer));

		List<Component> lines = new ArrayList<>(2);
		lines.add(Component.translatable(isFavorite
				? "tooltip.handytrader.unfavorite"
				: "tooltip.handytrader.favorite"));
		// The shift-click bulk gesture applies to favorites always, and to every
		// trade when bulkTradeAllTrades is on — hint wherever it's actually usable.
		if (HandyTraderConfig.get().enableBulkTrade
				&& (isFavorite || HandyTraderConfig.get().bulkTradeAllTrades)) {
			lines.add(Component.translatable("tooltip.handytrader.bulkHint")
					.withStyle(ChatFormatting.GRAY));
		}
		guiGraphics.setTooltipForNextFrame(this.font, lines, java.util.Optional.empty(), mouseX, mouseY);
	}

	@Unique
	private void handytrader$drawBookmarkCorner(GuiGraphicsExtractor g, int x, int y,
												 BookmarkPalette palette) {
		// Fill the triangle body
		for (int row = 0; row < BOOKMARK_SIZE; row++) {
			int width = BOOKMARK_SIZE - row;
			g.fill(x, y + row, x + width, y + row + 1, palette.fill());
		}
		// Highlight: top edge
		g.fill(x, y, x + BOOKMARK_SIZE, y + 1, palette.highlight());
		// Highlight: left edge
		g.fill(x, y, x + 1, y + BOOKMARK_SIZE, palette.highlight());
		// Shadow: diagonal hypotenuse
		for (int i = 0; i < BOOKMARK_SIZE; i++) {
			g.fill(x + BOOKMARK_SIZE - 1 - i, y + i,
					x + BOOKMARK_SIZE - i, y + i + 1, palette.shadow());
		}
	}

	// -- Bookmark click handling --

	@Inject(method = "mouseClicked(Lnet/minecraft/client/input/MouseButtonEvent;Z)Z", at = @At("HEAD"), cancellable = true)
	private void handytrader$onBookmarkClick(MouseButtonEvent event, boolean doubleClick,
											  CallbackInfoReturnable<Boolean> cir) {
		if (handytrader$villagerUUID == null) return;
		if (!HandyTraderConfig.get().enableFavorites) return;
		// Raw mouse button, not the container click button: SDL input numbers the left
		// button 1 (it was 0 under GLFW), so compare against the constant.
		if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) return;

		int i = handytrader$buttonAt(event.x(), event.y());
		if (i < 0) return;
		MerchantOffer offer = this.menu.getOffers().get(i);

		// Bulk-trade: Shift-click anywhere on a trade's button repeats it until the
		// inputs run out or the villager locks the trade. Scoped to favorites by
		// default; bulkTradeAllTrades extends it to every trade. Shift takes priority
		// over the corner toggle so the whole button is the bulk target.
		if (HandyTraderConfig.get().enableBulkTrade && event.hasShiftDown()) {
			boolean isFav = TradeFavorites.isFavorite(handytrader$villagerUUID, TradeHash.hash(offer));
			if (isFav || HandyTraderConfig.get().bulkTradeAllTrades) {
				handytrader$bulkTrade(i);
				cir.setReturnValue(true);
				return;
			}
		}

		// Bookmark corner (top-left of the button): plain click toggles the favorite.
		if (handytrader$inCorner(handytrader$tradeButtons.get(i), event.x(), event.y())) {
			TradeFavorites.toggleFavorite(handytrader$villagerUUID, TradeHash.hash(offer));
			TradeFavorites.save();

			// Re-sort and rebuild the buttons now.
			this.tradesChanged();

			Minecraft.getInstance().player.playSound(
					SoundEvents.AMETHYST_BLOCK_CHIME, 0.3F, 1.2F);

			cir.setReturnValue(true);
		}
	}

	/**
	 * Repeat the trade at {@code sortedIndex} (client/sorted order) until the player runs
	 * out of inputs, the trade goes out of stock, or the configured cap is hit.
	 *
	 * Each pass mirrors exactly what a human does — {@link #selectTrade(int)} selects the
	 * trade and auto-fills the payment slots (our {@code @WrapOperation} remaps the outgoing
	 * index to server order), then a {@code QUICK_MOVE} on the result slot takes the output,
	 * just like a shift-click. Every step sends the same real packets in order, so the server
	 * validates each trade — no custom packets, no dupe/loss risk if the client mispredicts.
	 *
	 * The bulk loop is modeled on Giselbaer's Easier Villager Trading / Villager Trading Plus
	 * (MIT licensed).
	 */
	@Unique
	private void handytrader$bulkTrade(int sortedIndex) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null) return;

		int max = HandyTraderConfig.get().bulkTradeMax;
		if (max <= 0) max = 256;

		MerchantOffers offers = this.menu.getOffers();
		if (sortedIndex >= offers.size()) return;
		MerchantOffer offer = offers.get(sortedIndex);

		// A trade can only run (maxUses - uses) more times before it locks until the
		// villager restocks. Cap to that up front so we don't fire clicks the server
		// will just reject. The client's offer carries the server's use counts.
		int remainingUses = Math.max(0, offer.getMaxUses() - offer.getUses());
		int limit = Math.min(max, remainingUses);

		Slot resultSlot = this.menu.getSlot(RESULT_SLOT);

		int traded = 0;
		while (traded < limit) {
			if (offer.isOutOfStock()) break;

			// Select the trade + auto-fill payment from inventory + notify the server.
			this.selectTrade(sortedIndex);

			// Payment couldn't be satisfied (inventory exhausted) — nothing left to take.
			if (!resultSlot.hasItem()) break;
			// Leftover payment can match a cheaper trade (vanilla falls back to any offer the
			// payment pays for); only ever take the trade the player shift-clicked.
			if (!ItemStack.isSameItemSameComponents(resultSlot.getItem(), offer.getResult())) break;

			// Take the trade output exactly like a shift-click on the result slot.
			// 26.4 passes slot widgets here; with null, vanilla uses the slot index
			// and sends the same click (the widget only adds bundle-scroll handling).
			this.slotClicked(null, RESULT_SLOT, 0, ContainerInput.QUICK_MOVE);
			traded++;
		}

		if (traded > 0) {
			mc.player.playSound(SoundEvents.VILLAGER_YES, 0.5F, 1.0F);
		}
	}
}

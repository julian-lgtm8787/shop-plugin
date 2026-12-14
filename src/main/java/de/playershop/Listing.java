package de.playershop;

import org.bukkit.inventory.ItemStack;

import java.util.UUID;

/**
 * An active (or reserved) item-for-item shop listing.
 *
 * @param id database identifier
 * @param seller owner of the listing
 * @param item one representative product item, including all metadata
 * @param amount product units available
 * @param paymentItem one representative payment item, including all metadata
 * @param paymentPerItem payment units required for each product unit
 */
public record Listing(long id, UUID seller, ItemStack item, int amount,
                      ItemStack paymentItem, int paymentPerItem) {
    public Listing {
        item = item.clone();
        paymentItem = paymentItem.clone();
    }

    @Override
    public ItemStack item() {
        return item.clone();
    }

    @Override
    public ItemStack paymentItem() {
        return paymentItem.clone();
    }
}

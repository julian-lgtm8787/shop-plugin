package de.playershop;

import org.bukkit.inventory.ItemStack;

import java.util.UUID;

/**
 * An active (or reserved) shop listing.
 *
 * @param id database identifier
 * @param seller owner of the listing
 * @param item one representative item, including all metadata
 * @param amount amount available
 * @param price total price for the full listing
 */
public record Listing(long id, UUID seller, ItemStack item, int amount, double price) {
    public Listing {
        item = item.clone();
    }

    @Override
    public ItemStack item() {
        return item.clone();
    }

    /** Returns the listing's average price for one item. */
    public double unitPrice() {
        return price / amount;
    }
}

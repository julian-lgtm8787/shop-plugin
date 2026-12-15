package de.playershop;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * PlayerShop plugin entry point, command handler, marketplace GUI and transaction coordinator.
 */
public final class PlayerShopPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private final ExecutorService databaseExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "PlayerShop-SQLite");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<UUID, Consumer<String>> chatPrompts = new ConcurrentHashMap<>();
    private volatile ShopDatabase database;
    private volatile boolean databaseReady;
    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("shop").setExecutor(this);
        getCommand("shop").setTabCompleter(this);

        File databaseFile = new File(getDataFolder(), getConfig().getString("database.file", "playershop.db"));
        databaseExecutor.execute(() -> {
            try {
                database = new ShopDatabase(databaseFile);
                database.initialize();
                databaseReady = true;
                getLogger().info("SQLite database is ready.");
            } catch (SQLException exception) {
                getLogger().log(Level.SEVERE, "Could not initialize PlayerShop's SQLite database.", exception);
            }
        });
    }

    @Override
    public void onDisable() {
        databaseReady = false;
        databaseExecutor.execute(() -> {
            if (database != null) {
                try {
                    database.close();
                } catch (SQLException exception) {
                    getLogger().log(Level.SEVERE, "Could not close the PlayerShop database cleanly.", exception);
                }
            }
        });
        databaseExecutor.shutdown();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("playershop.reload")) return deny(sender);
            reloadConfig();
            send(sender, "reload");
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("admin")) {
            return adminCommand(sender, args);
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use this command.");
            return true;
        }
        if (!player.hasPermission("playershop.use")) return deny(player);
        if (args.length == 0) {
            openMain(player, 0, null, getConfig().getString("gui.sort-default", "price_asc"));
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "create" -> createShop(player);
            case "manage" -> openManage(player, 0);
            case "delete" -> deleteOwnShop(player);
            case "list" -> openMain(player, 0, null, getConfig().getString("gui.sort-default", "price_asc"));
            case "search" -> {
                if (args.length < 2) {
                    prompt(player, "Gib einen Itemnamen oder Material-Key ein:", input ->
                            openMain(player, 0, input, getConfig().getString("gui.sort-default", "price_asc")));
                } else {
                    openMain(player, 0, String.join(" ", Arrays.copyOfRange(args, 1, args.length)),
                            getConfig().getString("gui.sort-default", "price_asc"));
                }
            }
            default -> player.sendMessage(color("&cVerwendung: /shop [create|manage|delete|list|search <item>|reload]"));
        }
        return true;
    }

    private boolean adminCommand(CommandSender sender, String[] args) {
        if (!sender.hasPermission("playershop.admin")) return deny(sender);
        if (args.length == 3 && args[1].equalsIgnoreCase("remove")) {
            long id;
            try {
                id = Long.parseLong(args[2]);
                if (id <= 0) throw new NumberFormatException();
            } catch (NumberFormatException exception) {
                sender.sendMessage(color("&cAngebots-ID muss eine positive Zahl sein."));
                return true;
            }
            submit(sender, db -> db.removeListing(id, null), listing -> {
                if (listing == null) {
                    sender.sendMessage(color("&cAngebot nicht gefunden."));
                    return;
                }
                deliverItems(listing.seller(), listing.item(), listing.amount());
                sender.sendMessage(color("&aAngebot " + id + " wurde entfernt."));
            });
            return true;
        }
        if (args.length == 3 && args[1].equalsIgnoreCase("delete")) {
            OfflinePlayer target = Bukkit.getOfflinePlayerIfCached(args[2]);
            if (target == null) {
                sender.sendMessage(color("&cSpieler ist dem Server nicht bekannt."));
                return true;
            }
            submit(sender, db -> db.deleteShop(target.getUniqueId()), listings -> {
                listings.forEach(listing -> deliverItems(listing.seller(), listing.item(), listing.amount()));
                sender.sendMessage(color("&aShop administrativ gelöscht; " + listings.size() + " Angebote wurden zurückgegeben."));
            });
            return true;
        }
        sender.sendMessage(color("&cVerwendung: /shop admin remove <angebots-id> | /shop admin delete <spieler>"));
        return true;
    }

    private void createShop(Player player) {
        if (!player.hasPermission("playershop.create")) {
            deny(player);
            return;
        }
        submit(player, db -> db.createShop(player.getUniqueId()), created ->
                send(player, created ? "shop-created" : "shop-exists"));
    }

    private void deleteOwnShop(Player player) {
        submit(player, db -> db.deleteShop(player.getUniqueId()), listings -> {
            if (listings.isEmpty()) {
                submit(player, db -> db.hasShop(player.getUniqueId()), exists -> {
                    if (!exists) send(player, "no-shop");
                    else send(player, "shop-deleted");
                });
            } else {
                listings.forEach(listing -> deliverItems(player.getUniqueId(), listing.item(), listing.amount()));
                send(player, "shop-deleted");
            }
        });
    }

    private void openMain(Player player, int page, String search, String sort) {
        int size = validGuiSize(getConfig().getInt("gui.size", 54));
        int contentSlots = size - 9;
        int perPage = Math.max(1, Math.min(contentSlots, getConfig().getInt("gui.offers-per-page", 45)));
        submit(player, db -> db.getListingsPage(null, search, sort, Math.max(0, page), perPage), result -> {
            int currentPage = result.page();
            int maxPage = maxPage(result.total(), perPage);
            MenuHolder holder = new MenuHolder(MenuType.MARKET, currentPage, search, sort);
            Inventory inventory = Bukkit.createInventory(holder, size,
                    color(getConfig().getString("gui.title", "&8PlayerShop")));
            holder.inventory = inventory;
            fillControlRow(inventory);
            for (int slot = 0; slot < result.listings().size(); slot++) {
                Listing listing = result.listings().get(slot);
                holder.listings.put(slot, listing.id());
                inventory.setItem(slot, listingIcon(listing));
            }
            int controls = size - 9;
            addButton(inventory, controls, currentPage > 0 ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                    currentPage > 0 ? "&eVorherige Seite" : "&7Erste Seite");
            addButton(inventory, controls + 2, Material.PAPER, "&eSeite " + (currentPage + 1) + "/" + (maxPage + 1),
                    "&7Treffer insgesamt: &f" + result.total());
            addButton(inventory, controls + 4, Material.EMERALD, "&aMein Shop verwalten",
                    "&7Eigene Angebote anzeigen", "&7Angebote erstellen oder entfernen");
            addButton(inventory, controls + 5, Material.HOPPER, "&6Sortierung", "&7Aktuell: &f" + sortLabel(sort),
                    "&eKlicke, um die Sortierung zu wechseln");
            addButton(inventory, controls + 6, Material.COMPASS, search == null ? "&bAngebote suchen"
                            : "&bSuche: &f" + shorten(search, 18),
                    "&7Nach Itemname oder Material filtern");
            addButton(inventory, controls + 7, currentPage < maxPage ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                    currentPage < maxPage ? "&eNächste Seite" : "&7Letzte Seite");
            if (search != null) addButton(inventory, controls + 1, Material.BARRIER, "&cSuche zurücksetzen",
                    "&7Alle Angebote anzeigen");
            addButton(inventory, controls + 8, Material.BOOK, "&fPlayerShop",
                    "&7Klicke auf ein Angebot, um Details zu sehen",
                    "&7und eine Kaufmenge auszuwählen.");
            if (result.total() == 0) {
                addButton(inventory, Math.min(22, controls - 1), Material.BARREL,
                        search == null ? "&7Noch keine Angebote" : "&7Keine Treffer",
                        search == null ? "&8Erstelle einen Shop mit &f/shop create"
                                : "&8Passe deinen Suchbegriff an oder setze ihn zurück.");
            }
            player.openInventory(inventory);
        });
    }

    private void openManage(Player player, int page) {
        int size = validGuiSize(getConfig().getInt("gui.size", 54));
        int perPage = size - 9;
        submit(player, db -> {
            if (!db.hasShop(player.getUniqueId())) return null;
            return db.getListingsPage(player.getUniqueId(), null, "newest", Math.max(0, page), perPage);
        }, result -> {
            if (result == null) {
                send(player, "no-shop");
                return;
            }
            int maxPage = maxPage(result.total(), perPage);
            int currentPage = result.page();
            MenuHolder holder = new MenuHolder(MenuType.MANAGE, currentPage, null, null);
            Inventory inventory = Bukkit.createInventory(holder, size,
                    color(getConfig().getString("gui.manage-title", "&8Dein Shop")));
            holder.inventory = inventory;
            fillControlRow(inventory);
            for (int slot = 0; slot < result.listings().size(); slot++) {
                Listing listing = result.listings().get(slot);
                holder.listings.put(slot, listing.id());
                ItemStack icon = listingIcon(listing);
                ItemMeta meta = icon.getItemMeta();
                List<String> lore = meta.hasLore() ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
                lore.add(color("&cKlicke, um Angebot zu entfernen"));
                meta.setLore(lore);
                icon.setItemMeta(meta);
                inventory.setItem(slot, icon);
            }
            int controls = size - 9;
            addButton(inventory, controls, Material.ARROW, "&eZum Markt");
            addButton(inventory, controls + 2, Material.PAPER, "&eSeite " + (currentPage + 1) + "/" + (maxPage + 1),
                    "&7Aktive Angebote: &f" + result.total());
            addButton(inventory, controls + 3, currentPage > 0 ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                    currentPage > 0 ? "&eVorherige Seite" : "&7Erste Seite");
            addButton(inventory, controls + 4, Material.CHEST, "&aAngebot erstellen",
                    "&7Wähle ein Item aus allen Minecraft-Items",
                    "&7Danach wählst du Item und Menge als Bezahlung.");
            addButton(inventory, controls + 7, currentPage < maxPage ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                    currentPage < maxPage ? "&eNächste Seite" : "&7Letzte Seite");
            addButton(inventory, controls + 8, Material.BOOK, "&fDein Shop",
                    "&7Klicke ein Angebot an, um es zu entfernen.");
            if (result.total() == 0) {
                addButton(inventory, Math.min(22, controls - 1), Material.CHEST,
                        "&7Noch keine Angebote", "&8Nutze &fAngebot erstellen&8, um zu starten.");
            }
            player.openInventory(inventory);
        });
    }

    private void openItemSelector(Player player) {
        openItemSelection(player, MenuType.SELECT_ITEM, null, 0, 0, null);
    }

    private void openCurrencySelector(Player player, ItemStack product, int productAmount) {
        openItemSelection(player, MenuType.SELECT_CURRENCY, product, productAmount, 0, null);
    }

    private void openItemSelection(Player player, MenuType type, ItemStack product, int productAmount,
                                   int page, String search) {
        String normalizedSearch = search == null ? null : search.trim().toLowerCase(Locale.ROOT);
        List<Material> materials = Arrays.stream(Material.values())
                .filter(material -> material.isItem() && !material.isAir())
                .filter(material -> normalizedSearch == null || normalizedSearch.isEmpty()
                        || material.name().toLowerCase(Locale.ROOT).contains(normalizedSearch)
                        || material.name().toLowerCase(Locale.ROOT).replace('_', ' ').contains(normalizedSearch))
                .sorted((left, right) -> left.name().compareTo(right.name()))
                .toList();
        int perPage = 45;
        int currentPage = Math.max(0, Math.min(page, maxPage(materials.size(), perPage)));
        int start = currentPage * perPage;
        int end = Math.min(materials.size(), start + perPage);

        MenuHolder holder = new MenuHolder(type, currentPage, normalizedSearch, null);
        holder.selectedProduct = product == null ? null : product.clone();
        holder.productAmount = productAmount;
        String title = type == MenuType.SELECT_CURRENCY
                ? getConfig().getString("gui.currency-title", "&8Zahlungs-Item auswählen")
                : getConfig().getString("gui.select-title", "&8Verkaufs-Item auswählen");
        Inventory inventory = Bukkit.createInventory(holder, 54,
                color(title));
        holder.inventory = inventory;
        fillControlRow(inventory);
        for (int index = start; index < end; index++) {
            int slot = index - start;
            Material material = materials.get(index);
            ItemStack item = type == MenuType.SELECT_ITEM
                    ? firstInventoryItem(player, material) : null;
            if (item == null) item = new ItemStack(material);
            holder.items.put(slot, item.clone());
            if (type == MenuType.SELECT_ITEM) {
                int available = countSimilarItems(player, item);
                setLore(item, List.of("&7Im Inventar: &f" + available,
                        available > 0 ? "&eKlicke zum Auswählen" : "&cNicht im Inventar"));
            } else {
                setLore(item, List.of("&7Als Zahlungs-Item verwenden",
                        "&eKlicke zum Auswählen"));
            }
            inventory.setItem(slot, item.clone());
        }
        addButton(inventory, 45, Material.ARROW, type == MenuType.SELECT_CURRENCY
                ? "&eZurück zur Verkaufsmenge" : "&eZurück zur Verwaltung");
        addButton(inventory, 46, currentPage > 0 ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                currentPage > 0 ? "&eVorherige Seite" : "&7Erste Seite");
        addButton(inventory, 47, Material.PAPER, "&eSeite " + (currentPage + 1) + "/" + (maxPage(materials.size(), perPage) + 1),
                "&7Items gefunden: &f" + materials.size(),
                normalizedSearch == null || normalizedSearch.isEmpty()
                        ? "&7Filter: &fAlle Items"
                        : "&7Filter: &f" + normalizedSearch);
        addButton(inventory, 48, currentPage < maxPage(materials.size(), perPage) ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                currentPage < maxPage(materials.size(), perPage) ? "&eNächste Seite" : "&7Letzte Seite");
        addButton(inventory, 49, Material.BARRIER, "&cAbbrechen", "&7Zurück zur Shopverwaltung");
        addButton(inventory, 50, Material.BOOK, "&fItem auswählen",
                "&7Wähle einen Gegenstand", "&7aus allen Minecraft-Items.");
        addButton(inventory, 51, Material.COMPASS, "&bItems durchsuchen",
                "&7Nach Name oder Material-Key filtern");
        if (normalizedSearch != null && !normalizedSearch.isEmpty()) {
            addButton(inventory, 52, Material.BARRIER, "&cSuche zurücksetzen",
                    "&7Alle Items erneut anzeigen");
        }
        if (materials.isEmpty()) {
            addButton(inventory, 22, Material.BARRIER, "&cKeine Items gefunden",
                    "&7Versuche einen anderen Suchbegriff");
        }
        player.openInventory(inventory);
    }

    private void openQuantityMenu(Player player, MenuType type, ItemStack product, int productAmount,
                                  ItemStack paymentItem, int value, int maximum) {
        MenuHolder holder = new MenuHolder(type, 0, null, null);
        holder.selectedProduct = product.clone();
        holder.productAmount = productAmount;
        holder.paymentItem = paymentItem == null ? null : paymentItem.clone();
        holder.quantity = Math.max(1, Math.min(value, maximum));
        holder.maximum = maximum;
        String title = type == MenuType.PRODUCT_AMOUNT
                ? getConfig().getString("gui.product-amount-title", "&8Verkaufsmenge")
                : getConfig().getString("gui.payment-amount-title", "&8Zahlungsmenge");
        Inventory inventory = Bukkit.createInventory(holder, 54, color(title));
        holder.inventory = inventory;
        fillControlRow(inventory);
        ItemStack display = (type == MenuType.PRODUCT_AMOUNT ? product : paymentItem).clone();
        display.setAmount(Math.max(1, Math.min(display.getMaxStackSize(), holder.quantity)));
        setLore(display, List.of(type == MenuType.PRODUCT_AMOUNT
                ? "&7Menge im Angebot: &f" + holder.quantity + " / " + maximum
                : "&7Zahlung pro Verkaufsstück: &f" + holder.quantity));
        inventory.setItem(13, display);
        addButton(inventory, 19, Material.REDSTONE, "&c-64");
        addButton(inventory, 20, Material.REDSTONE, "&c-16");
        addButton(inventory, 21, Material.REDSTONE, "&c-1");
        addButton(inventory, 22, Material.PAPER, "&eMenge: &f" + holder.quantity,
                "&7Minimum: &f1", "&7Maximum: &f" + maximum);
        addButton(inventory, 23, Material.EMERALD, "&a+1");
        addButton(inventory, 24, Material.EMERALD, "&a+16");
        addButton(inventory, 25, Material.EMERALD, "&a+64");
        addButton(inventory, 31, Material.HOPPER, "&6Maximum verwenden",
                "&7Auf &f" + maximum + " &7setzen");
        addButton(inventory, 45, Material.ARROW, "&eZurück");
        addButton(inventory, 49, Material.LIME_DYE,
                type == MenuType.PRODUCT_AMOUNT ? "&aZahlungs-Item wählen" : "&aWeiter zur Bestätigung");
        addButton(inventory, 53, Material.BARRIER, "&cAbbrechen");
        player.openInventory(inventory);
    }

    private void openListingConfirmation(Player player, ItemStack product, int productAmount,
                                         ItemStack paymentItem, int paymentPerItem) {
        MenuHolder holder = new MenuHolder(MenuType.CONFIRM_LISTING, 0, null, null);
        holder.selectedProduct = product.clone();
        holder.productAmount = productAmount;
        holder.paymentItem = paymentItem.clone();
        holder.quantity = paymentPerItem;
        Inventory inventory = Bukkit.createInventory(holder, 54,
                color(getConfig().getString("gui.confirm-title", "&8Angebot bestätigen")));
        holder.inventory = inventory;
        fillControlRow(inventory);

        ItemStack productIcon = product.clone();
        productIcon.setAmount(Math.min(productIcon.getMaxStackSize(), productAmount));
        setLore(productIcon, List.of("&7Du verkaufst", "&f" + productAmount + "x " + itemName(product)));
        inventory.setItem(20, productIcon);
        ItemStack paymentIcon = paymentItem.clone();
        paymentIcon.setAmount(Math.min(paymentIcon.getMaxStackSize(), paymentPerItem));
        setLore(paymentIcon, List.of("&7Du erhältst pro Stück",
                "&f" + paymentPerItem + "x " + itemName(paymentItem),
                "&7Gesamt: &f" + (long) productAmount * paymentPerItem + "x"));
        inventory.setItem(24, paymentIcon);
        addButton(inventory, 22, Material.WRITABLE_BOOK, "&eAngebotsübersicht",
                "&7Verkauf: &f" + productAmount + "x " + itemName(product),
                "&7Bezahlung je Stück: &f" + paymentPerItem + "x " + itemName(paymentItem),
                "&7Gesamt bei Verkauf: &f" + (long) productAmount * paymentPerItem + "x "
                        + itemName(paymentItem));
        addButton(inventory, 45, Material.ARROW, "&eZahlung ändern");
        addButton(inventory, 49, Material.LIME_DYE, "&aAngebot veröffentlichen",
                "&7Die Verkaufs-Items werden jetzt reserviert.");
        addButton(inventory, 53, Material.BARRIER, "&cAbbrechen");
        player.openInventory(inventory);
    }

    private void setLore(ItemStack item, List<String> lore) {
        ItemMeta meta = item.getItemMeta();
        List<String> combined = meta.hasLore() ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
        if (!combined.isEmpty()) combined.add("");
        combined.addAll(lore.stream().map(PlayerShopPlugin::color).toList());
        meta.setLore(combined);
        item.setItemMeta(meta);
    }

    private void adjustQuantity(Player player, MenuHolder holder, int slot) {
        long updated = holder.quantity;
        switch (slot) {
            case 19 -> updated -= 64;
            case 20 -> updated -= 16;
            case 21 -> updated--;
            case 23 -> updated++;
            case 24 -> updated += 16;
            case 25 -> updated += 64;
            case 31 -> updated = holder.maximum;
            default -> { return; }
        }
        int quantity = (int) Math.max(1, Math.min(holder.maximum, updated));
        if (holder.type == MenuType.PRODUCT_AMOUNT) {
            openQuantityMenu(player, holder.type, holder.selectedProduct, quantity,
                    null, quantity, holder.maximum);
        } else {
            openQuantityMenu(player, holder.type, holder.selectedProduct, holder.productAmount,
                    holder.paymentItem, quantity, holder.maximum);
        }
    }

    private void createListing(Player player, ItemStack item, int amount,
                               ItemStack paymentItem, int paymentPerItem) {
        int maxListings = Math.max(1, getConfig().getInt("gui.max-offers-per-player", 20));
        if (!player.hasPermission("playershop.create")) {
            deny(player);
            return;
        }
        if (!databaseReady) {
            player.sendMessage(color("&cDie Datenbank ist noch nicht bereit. Versuche es gleich erneut."));
            return;
        }
        if (!removeFromInventory(player, item, amount)) {
            send(player, "not-enough-items");
            return;
        }
        submit(player, db -> {
            if (!db.hasShop(player.getUniqueId())) throw new IllegalStateException("NO_SHOP");
            if (db.countListings(player.getUniqueId()) >= maxListings) throw new IllegalStateException("LIMIT");
            return db.createListing(player.getUniqueId(), item, amount, paymentItem, paymentPerItem);
        }, id -> {
            send(player, "offer-created");
            if (player.isOnline()) openManage(player, 0);
        }, exception -> {
            deliverItems(player.getUniqueId(), item, amount);
            if ("NO_SHOP".equals(exception.getMessage())) send(player, "no-shop");
            else if ("LIMIT".equals(exception.getMessage())) player.sendMessage(color("&cDu hast die maximale Angebotsanzahl erreicht."));
            else showError(player, exception);
        });
    }

    private void purchase(Player buyer, long listingId) {
        prompt(buyer, "Wie viele Einheiten möchtest du kaufen?", input -> {
            int amount;
            try {
                amount = Integer.parseInt(input.trim());
                if (amount <= 0) throw new NumberFormatException();
            } catch (NumberFormatException exception) {
                send(buyer, "invalid-input");
                return;
            }
            submit(buyer, db -> db.reserve(listingId, amount), reserved -> {
                if (reserved == null) {
                    send(buyer, "purchase-failed");
                    return;
                }
                if (!buyer.isOnline()) {
                    restoreReservation(buyer, reserved, "purchase-failed");
                    return;
                }
                if (reserved.seller().equals(buyer.getUniqueId())) {
                    restoreReservation(buyer, reserved, "Du kannst dein eigenes Angebot nicht kaufen.");
                    return;
                }
                int paymentAmount;
                try {
                    paymentAmount = Math.multiplyExact(reserved.paymentPerItem(), reserved.amount());
                } catch (ArithmeticException exception) {
                    restoreReservation(buyer, reserved, "purchase-failed");
                    return;
                }
                if (!removeFromInventory(buyer, reserved.paymentItem(), paymentAmount)) {
                    restoreReservation(buyer, reserved, "not-enough-items");
                    return;
                }
                completePurchase(buyer, reserved, paymentAmount);
            });
        });
    }

    private void completePurchase(Player buyer, Listing listing, int paymentAmount) {
        Player seller = Bukkit.getPlayer(listing.seller());
        if (seller != null) {
            deliverItems(seller, listing.paymentItem(), paymentAmount);
            sendPaymentNotice(seller, listing.paymentItem(), paymentAmount, buyer.getName());
            finishPurchase(buyer, listing, paymentAmount);
            return;
        }
        submit(buyer, db -> {
            db.storePaymentMail(listing.seller(), listing.paymentItem(), paymentAmount, buyer.getName());
            return null;
        }, ignored -> {
            Player onlineSeller = Bukkit.getPlayer(listing.seller());
            if (onlineSeller != null) claimMailWhenReady(onlineSeller, 0);
            finishPurchase(buyer, listing, paymentAmount);
        }, exception -> {
            getLogger().log(Level.SEVERE, "Could not persist item payment for seller " + listing.seller(), exception);
            deliverItems(buyer.getUniqueId(), listing.paymentItem(), paymentAmount);
            restoreReservation(buyer, listing, "purchase-failed");
        });
    }

    private void finishPurchase(Player buyer, Listing listing, int paymentAmount) {
        deliverItems(buyer.getUniqueId(), listing.item(), listing.amount());
        submit(buyer, db -> {
            db.completeSale(listing.seller(), listing.amount());
            return null;
        }, ignored -> {});
        if (buyer.isOnline()) {
            send(buyer, "purchase-success", Map.of(
                    "amount", Integer.toString(listing.amount()),
                    "item", itemName(listing.item()),
                    "payment_amount", Integer.toString(paymentAmount),
                    "payment_item", itemName(listing.paymentItem())));
        }
    }

    private void restoreReservation(Player player, Listing listing, String message) {
        submit(player, db -> {
            return db.restore(listing);
        }, mailed -> {
            if (mailed) {
                Player seller = Bukkit.getPlayer(listing.seller());
                if (seller != null) claimMailWhenReady(seller, 0);
            }
            if (message.equals("purchase-failed") || message.equals("not-enough-items")) send(player, message);
            else player.sendMessage(color("&c" + message));
        }, exception -> {
            getLogger().log(Level.SEVERE, "CRITICAL: Could not restore reserved listing " + listing.id(), exception);
            player.sendMessage(color("&c" + message + " Bitte kontaktiere einen Administrator."));
        });
    }

    private void removeManagedListing(Player player, long id) {
        submit(player, db -> db.removeListing(id, player.getUniqueId()), listing -> {
            if (listing == null) {
                send(player, "purchase-failed");
                return;
            }
            deliverItems(player.getUniqueId(), listing.item(), listing.amount());
            send(player, "offer-removed");
            openManage(player, 0);
        });
    }

    private ItemStack listingIcon(Listing listing) {
        ItemStack icon = listing.item();
        icon.setAmount(Math.max(1, Math.min(icon.getMaxStackSize(), listing.amount())));
        ItemMeta meta = icon.getItemMeta();
        List<String> lore = meta.hasLore() ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
        if (!lore.isEmpty()) lore.add("");
        lore.add(color("&8&m--------------------"));
        lore.add(color("&7Verkäufer: &f" + sellerName(listing.seller())));
        lore.add(color("&7Auf Lager: &f" + listing.amount() + " Stück"));
        int maxDurability = icon.getType().getMaxDurability();
        if (maxDurability > 0 && meta instanceof Damageable damageable) {
            int currentDurability = Math.max(0, maxDurability - damageable.getDamage());
            int durabilityPercent = currentDurability * 100 / maxDurability;
            lore.add(color("&7Haltbarkeit: &f" + currentDurability + "/" + maxDurability
                    + " (&e" + durabilityPercent + "%&f)"));
        }
        if (!meta.getEnchants().isEmpty()) {
            lore.add(color("&7Verzauberungen:"));
            meta.getEnchants().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey((left, right) ->
                            left.getKey().compareTo(right.getKey())))
                    .forEach(entry -> {
                        String name = entry.getKey().getKey().getKey();
                        String displayName = name.substring(0, 1).toUpperCase(Locale.ROOT)
                                + name.substring(1).replace('_', ' ');
                        lore.add(color("&b" + displayName + " &f" + entry.getValue()));
                    });
        }
        lore.add(color("&8&m--------------------"));
        lore.add(color("&7Zahlung pro Stück: &a" + listing.paymentPerItem() + "x "
                + itemName(listing.paymentItem())));
        lore.add(color("&eLinksklick: &fKaufen"));
        lore.add(color("&8Du wählst danach die Menge."));
        meta.setLore(lore);
        icon.setItemMeta(meta);
        return icon;
    }

    private void handleMenuClick(Player player, MenuHolder holder, int slot) {
        switch (holder.type) {
            case SELECT_ITEM, SELECT_CURRENCY -> {
                if (slot == 45) {
                    if (holder.type == MenuType.SELECT_CURRENCY) {
                        openQuantityMenu(player, MenuType.PRODUCT_AMOUNT, holder.selectedProduct,
                                holder.productAmount, null, holder.productAmount,
                                countSimilarItems(player, holder.selectedProduct));
                    } else {
                        openManage(player, 0);
                    }
                    return;
                }
                if (slot == 46) {
                    openItemSelection(player, holder.type, holder.selectedProduct, holder.productAmount,
                            holder.page - 1, holder.search);
                    return;
                }
                if (slot == 48) {
                    openItemSelection(player, holder.type, holder.selectedProduct, holder.productAmount,
                            holder.page + 1, holder.search);
                    return;
                }
                if (slot == 51) {
                    prompt(player, "Gib einen Itemnamen oder Material-Key ein:", input ->
                            openItemSelection(player, holder.type, holder.selectedProduct,
                                    holder.productAmount, 0, input));
                    return;
                }
                if (slot == 52) {
                    openItemSelection(player, holder.type, holder.selectedProduct,
                            holder.productAmount, 0, null);
                    return;
                }
                if (slot == 49) {
                    openManage(player, 0);
                    send(player, "cancelled");
                    return;
                }
                ItemStack selected = holder.items.get(slot);
                if (selected == null) return;
                if (holder.type == MenuType.SELECT_ITEM) {
                    ItemStack product = selected.clone();
                    product.setAmount(1);
                    int available = countSimilarItems(player, product);
                    if (available < 1) {
                        send(player, "not-enough-items");
                        openItemSelector(player);
                        return;
                    }
                    openQuantityMenu(player, MenuType.PRODUCT_AMOUNT, product, selected.getAmount(),
                            null, selected.getAmount(), available);
                } else {
                    ItemStack paymentItem = selected.clone();
                    paymentItem.setAmount(1);
                    int maximum = Integer.MAX_VALUE / holder.productAmount;
                    openQuantityMenu(player, MenuType.PAYMENT_AMOUNT, holder.selectedProduct,
                            holder.productAmount, paymentItem, 1, maximum);
                }
            }
            case PRODUCT_AMOUNT -> {
                if (slot >= 19 && slot <= 25 || slot == 31) {
                    adjustQuantity(player, holder, slot);
                } else if (slot == 45) {
                    openItemSelector(player);
                } else if (slot == 49) {
                    openCurrencySelector(player, holder.selectedProduct, holder.quantity);
                } else if (slot == 53) {
                    openManage(player, 0);
                    send(player, "cancelled");
                }
            }
            case PAYMENT_AMOUNT -> {
                if (slot >= 19 && slot <= 25 || slot == 31) {
                    adjustQuantity(player, holder, slot);
                } else if (slot == 45) {
                    openCurrencySelector(player, holder.selectedProduct, holder.productAmount);
                } else if (slot == 49) {
                    openListingConfirmation(player, holder.selectedProduct, holder.productAmount,
                            holder.paymentItem, holder.quantity);
                } else if (slot == 53) {
                    openManage(player, 0);
                    send(player, "cancelled");
                }
            }
            case CONFIRM_LISTING -> {
                if (slot == 45) {
                    int maximum = Integer.MAX_VALUE / holder.productAmount;
                    openQuantityMenu(player, MenuType.PAYMENT_AMOUNT, holder.selectedProduct,
                            holder.productAmount, holder.paymentItem, holder.quantity, maximum);
                } else if (slot == 49) {
                    createListing(player, holder.selectedProduct, holder.productAmount,
                            holder.paymentItem, holder.quantity);
                } else if (slot == 53) {
                    openManage(player, 0);
                    send(player, "cancelled");
                }
            }
            case MARKET -> {
                if (holder.listings.containsKey(slot)) {
                    purchase(player, holder.listings.get(slot));
                } else if (slot == holder.inventory.getSize() - 9) {
                    openMain(player, holder.page - 1, holder.search, holder.sort);
                } else if (slot == holder.inventory.getSize() - 2) {
                    openMain(player, holder.page + 1, holder.search, holder.sort);
                } else if (slot == holder.inventory.getSize() - 5) {
                    openManage(player, 0);
                } else if (slot == holder.inventory.getSize() - 3) {
                    prompt(player, "Gib einen Itemnamen oder Material-Key ein:", input ->
                            openMain(player, 0, input, holder.sort));
                } else if (slot == holder.inventory.getSize() - 4) {
                    String next = switch (holder.sort) {
                        case "price_asc" -> "price_desc";
                        case "price_desc" -> "newest";
                        default -> "price_asc";
                    };
                    openMain(player, 0, holder.search, next);
                } else if (slot == holder.inventory.getSize() - 8) {
                    openMain(player, 0, null, holder.sort);
                }
            }
            case MANAGE -> {
                if (holder.listings.containsKey(slot)) {
                    removeManagedListing(player, holder.listings.get(slot));
                } else if (slot == holder.inventory.getSize() - 5) {
                    submit(player, db -> db.hasShop(player.getUniqueId()), exists -> {
                        if (!exists) send(player, "no-shop");
                        else openItemSelector(player);
                    });
                } else if (slot == holder.inventory.getSize() - 9) {
                    openMain(player, 0, null, getConfig().getString("gui.sort-default", "price_asc"));
                } else if (slot == holder.inventory.getSize() - 6) {
                    openManage(player, holder.page - 1);
                } else if (slot == holder.inventory.getSize() - 2) {
                    openManage(player, holder.page + 1);
                }
            }
        }
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)
                || !(event.getView().getTopInventory().getHolder() instanceof MenuHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        handleMenuClick(player, holder, event.getSlot());
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof MenuHolder) event.setCancelled(true);
    }

    @EventHandler
    public void onChat(AsyncPlayerChatEvent event) {
        Consumer<String> prompt = chatPrompts.remove(event.getPlayer().getUniqueId());
        if (prompt == null) return;
        event.setCancelled(true);
        String input = event.getMessage();
        runSync(() -> {
            if (input.equalsIgnoreCase("cancel")) {
                send(event.getPlayer(), "cancelled");
            } else {
                prompt.accept(input);
            }
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        claimMailWhenReady(event.getPlayer(), 0);
    }

    private void claimMailWhenReady(Player player, int attempt) {
        if (!player.isOnline()) return;
        if (!databaseReady) {
            if (attempt < 60) Bukkit.getScheduler().runTaskLater(this,
                    () -> claimMailWhenReady(player, attempt + 1), 20L);
            return;
        }
        submit(player, db -> db.claimMail(player.getUniqueId()), mail -> {
            int returnedItems = 0;
            for (ShopDatabase.MailItem item : mail) {
                deliverItems(player, item.item(), item.amount());
                if ("PAYMENT".equals(item.type())) {
                    sendPaymentNotice(player, item.item(), item.amount(), item.sender());
                } else {
                    returnedItems++;
                }
            }
            if (returnedItems > 0) {
                player.sendMessage(color("&aDu hast " + returnedItems + " ausstehende Rückgabe(n) erhalten."));
            }
        });
    }

    private void sendPaymentNotice(Player seller, ItemStack paymentItem, int amount, String buyerName) {
        send(seller, "payment-received", Map.of(
                "amount", Integer.toString(amount),
                "item", itemName(paymentItem),
                "buyer", buyerName));
    }

    private void prompt(Player player, String message, Consumer<String> callback) {
        chatPrompts.put(player.getUniqueId(), callback);
        player.closeInventory();
        player.sendMessage(color("&e" + message + " &7(oder &ccancel&7)"));
    }

    private boolean removeFromInventory(Player player, ItemStack prototype, int amount) {
        int available = 0;
        for (ItemStack item : player.getInventory().getStorageContents()) {
            if (item != null && item.isSimilar(prototype)) available += item.getAmount();
        }
        if (available < amount) return false;
        int remaining = amount;
        ItemStack[] contents = player.getInventory().getStorageContents();
        for (int slot = 0; slot < contents.length && remaining > 0; slot++) {
            ItemStack item = contents[slot];
            if (item == null || !item.isSimilar(prototype)) continue;
            int take = Math.min(item.getAmount(), remaining);
            item.setAmount(item.getAmount() - take);
            if (item.getAmount() <= 0) contents[slot] = null;
            remaining -= take;
        }
        player.getInventory().setStorageContents(contents);
        return true;
    }

    private int countSimilarItems(Player player, ItemStack prototype) {
        long count = 0;
        for (ItemStack item : player.getInventory().getStorageContents()) {
            if (item != null && item.isSimilar(prototype)) count += item.getAmount();
        }
        return (int) Math.min(Integer.MAX_VALUE, count);
    }

    private ItemStack firstInventoryItem(Player player, Material material) {
        for (ItemStack item : player.getInventory().getStorageContents()) {
            if (item != null && item.getType() == material) return item.clone();
        }
        return null;
    }

    private void deliverItems(Player player, ItemStack prototype, int amount) {
        int remaining = amount;
        while (remaining > 0) {
            ItemStack stack = prototype.clone();
            int stackAmount = Math.min(remaining, stack.getMaxStackSize());
            stack.setAmount(stackAmount);
            Map<Integer, ItemStack> overflow = player.getInventory().addItem(stack);
            for (ItemStack item : overflow.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), item);
            }
            remaining -= stackAmount;
        }
    }

    private void deliverItems(UUID playerId, ItemStack prototype, int amount) {
        Player online = Bukkit.getPlayer(playerId);
        if (online != null) {
            deliverItems(online, prototype, amount);
        } else {
            submit(Bukkit.getConsoleSender(), db -> {
                db.storeMail(playerId, prototype, amount);
                return null;
            }, ignored -> {});
        }
    }

    private <T> void submit(CommandSender recipient, DatabaseTask<T> task, Consumer<T> success) {
        submit(recipient, task, success, exception -> showError(recipient, exception));
    }

    private <T> void submit(CommandSender recipient, DatabaseTask<T> task, Consumer<T> success,
                            Consumer<Exception> failure) {
        if (!databaseReady) {
            recipient.sendMessage(color("&cDie Datenbank ist noch nicht bereit oder konnte nicht geladen werden."));
            return;
        }
        CompletableFuture.supplyAsync(() -> {
            try {
                return task.run(database);
            } catch (Exception exception) {
                throw new java.util.concurrent.CompletionException(exception);
            }
        }, databaseExecutor).whenComplete((result, throwable) -> runSync(() -> {
            if (!isEnabled()) return;
            if (throwable != null) {
                Throwable cause = throwable.getCause() == null ? throwable : throwable.getCause();
                Exception exception = cause instanceof Exception e ? e : new Exception(cause);
                failure.accept(exception);
            } else {
                success.accept(result);
            }
        }));
    }

    private void showError(CommandSender recipient, Exception exception) {
        getLogger().log(Level.SEVERE, "PlayerShop database operation failed.", exception);
        recipient.sendMessage(color("&cEin Datenbankfehler ist aufgetreten. Details stehen im Server-Log."));
    }

    private void runSync(Runnable runnable) {
        if (Bukkit.isPrimaryThread()) runnable.run();
        else Bukkit.getScheduler().runTask(this, runnable);
    }

    private void send(CommandSender recipient, String key) {
        send(recipient, key, Map.of());
    }

    private void send(CommandSender recipient, String key, Map<String, String> values) {
        String prefix = getConfig().getString("messages.prefix", "&8[&aPlayerShop&8] ");
        String message = getConfig().getString("messages." + key, "&c" + key);
        for (Map.Entry<String, String> value : values.entrySet()) {
            message = message.replace("{" + value.getKey() + "}", value.getValue());
        }
        recipient.sendMessage(color(prefix + message));
    }

    private boolean deny(CommandSender sender) {
        sender.sendMessage(color("&cDafür hast du keine Berechtigung."));
        return true;
    }

    private String sellerName(UUID id) {
        OfflinePlayer player = Bukkit.getOfflinePlayer(id);
        return player.getName() == null ? id.toString().substring(0, 8) : player.getName();
    }

    private static String itemName(ItemStack item) {
        if (item.hasItemMeta() && item.getItemMeta().hasDisplayName()) return item.getItemMeta().getDisplayName();
        String[] parts = item.getType().name().toLowerCase(Locale.ROOT).split("_");
        StringBuilder name = new StringBuilder();
        for (String part : parts) {
            if (!name.isEmpty()) name.append(' ');
            name.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return name.toString();
    }

    private static String sortLabel(String sort) {
        return switch (sort) {
            case "price_desc" -> "Zahlungsmenge absteigend";
            case "newest" -> "Neueste";
            default -> "Zahlungsmenge aufsteigend";
        };
    }

    private static int maxPage(long total, int pageSize) {
        long pages = Math.max(0, (total - 1) / pageSize);
        return (int) Math.min(Integer.MAX_VALUE, pages);
    }

    private static int validGuiSize(int requested) {
        return requested >= 27 && requested <= 54 && requested % 9 == 0 ? requested : 54;
    }

    private static void addButton(Inventory inventory, int slot, Material material, String name, String... lore) {
        if (slot >= inventory.getSize()) return;
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(color(name));
        if (lore.length > 0) meta.setLore(Arrays.stream(lore).map(PlayerShopPlugin::color).toList());
        item.setItemMeta(meta);
        inventory.setItem(slot, item);
    }

    private static void fillControlRow(Inventory inventory) {
        int first = inventory.getSize() - 9;
        for (int slot = first; slot < inventory.getSize(); slot++) {
            addButton(inventory, slot, Material.BLACK_STAINED_GLASS_PANE, " ");
        }
    }

    private static String shorten(String text, int maxLength) {
        if (text.length() <= maxLength) return text;
        return text.substring(0, maxLength - 3) + "...";
    }

    private static String color(String text) {
        return ChatColor.translateAlternateColorCodes('&', text);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return Arrays.asList("create", "manage", "delete", "list", "search", "reload", "admin");
        if (args.length == 2 && args[0].equalsIgnoreCase("admin") && sender.hasPermission("playershop.admin")) {
            return Arrays.asList("remove", "delete");
        }
        return List.of();
    }

    private enum MenuType {
        MARKET, MANAGE, SELECT_ITEM, SELECT_CURRENCY, PRODUCT_AMOUNT, PAYMENT_AMOUNT, CONFIRM_LISTING
    }

    private static final class MenuHolder implements InventoryHolder {
        private final MenuType type;
        private final int page;
        private final String search;
        private final String sort;
        private final Map<Integer, Long> listings = new HashMap<>();
        private final Map<Integer, ItemStack> items = new HashMap<>();
        private ItemStack selectedProduct;
        private ItemStack paymentItem;
        private int productAmount;
        private int quantity;
        private int maximum;
        private Inventory inventory;

        private MenuHolder(MenuType type, int page, String search, String sort) {
            this.type = type;
            this.page = page;
            this.search = search;
            this.sort = sort;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    @FunctionalInterface
    private interface DatabaseTask<T> {
        T run(ShopDatabase database) throws Exception;
    }
}

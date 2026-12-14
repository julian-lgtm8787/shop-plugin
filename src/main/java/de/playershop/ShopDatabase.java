package de.playershop;

import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * SQLite persistence. Every method is called only from PlayerShop's single database executor.
 */
public final class ShopDatabase implements AutoCloseable {
    private final File file;
    private Connection connection;

    public ShopDatabase(File file) {
        this.file = file;
    }

    /** Opens the SQLite database and creates or upgrades its tables. */
    public void initialize() throws SQLException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new SQLException("Could not create database directory " + parent);
        }
        connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS shops (
                        owner TEXT PRIMARY KEY,
                        created_at INTEGER NOT NULL,
                        sold_count INTEGER NOT NULL DEFAULT 0,
                        sold_value REAL NOT NULL DEFAULT 0
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS item_mail (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        player TEXT NOT NULL,
                        item BLOB NOT NULL,
                        amount INTEGER NOT NULL CHECK(amount > 0),
                        mail_type TEXT NOT NULL DEFAULT 'RETURN',
                        sender TEXT NOT NULL DEFAULT 'PlayerShop'
                    )
                    """);
        }
        if (!hasColumn("item_mail", "mail_type")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE item_mail ADD COLUMN mail_type TEXT NOT NULL DEFAULT 'RETURN'");
            }
        }
        if (!hasColumn("item_mail", "sender")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE item_mail ADD COLUMN sender TEXT NOT NULL DEFAULT 'PlayerShop'");
            }
        }
        if (!tableExists("listings")) {
            createListingsTable();
        } else if (!hasColumn("listings", "payment_item")
                || !hasColumn("listings", "payment_per_item")) {
            migrateLegacyListings();
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE INDEX IF NOT EXISTS listings_seller_idx ON listings(seller)");
            statement.execute("CREATE INDEX IF NOT EXISTS listings_amount_idx ON listings(amount)");
        }
    }

    private boolean tableExists(String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            statement.setString(1, table);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private boolean hasColumn(String table, String column) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (result.next()) {
                if (column.equalsIgnoreCase(result.getString("name"))) return true;
            }
            return false;
        }
    }

    private void createListingsTable() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE listings (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        seller TEXT NOT NULL REFERENCES shops(owner) ON DELETE CASCADE,
                        item BLOB NOT NULL,
                        amount INTEGER NOT NULL CHECK(amount > 0),
                        payment_item BLOB NOT NULL,
                        payment_per_item INTEGER NOT NULL CHECK(payment_per_item > 0),
                        created_at INTEGER NOT NULL
                    )
                    """);
        }
    }

    private void migrateLegacyListings() throws SQLException {
        connection.setAutoCommit(false);
        try {
            List<LegacyRefund> refunds = new ArrayList<>();
            try (Statement select = connection.createStatement();
                 ResultSet result = select.executeQuery("SELECT seller,item,amount FROM listings")) {
                while (result.next()) {
                    try {
                        refunds.add(new LegacyRefund(UUID.fromString(result.getString("seller")),
                                ItemStack.deserializeBytes(result.getBytes("item")), result.getInt("amount")));
                    } catch (IllegalArgumentException exception) {
                        throw new SQLException("Could not migrate a legacy listing refund.", exception);
                    }
                }
            }
            for (LegacyRefund refund : refunds) {
                storeMail(refund.player(), refund.item(), refund.amount());
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE listings");
            }
            createListingsTable();
            connection.commit();
        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /** Creates a shop unless the player already has one. */
    public boolean createShop(UUID owner) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR IGNORE INTO shops(owner, created_at) VALUES(?, ?)")) {
            statement.setString(1, owner.toString());
            statement.setLong(2, System.currentTimeMillis());
            return statement.executeUpdate() == 1;
        }
    }

    /** Checks whether the player owns a shop. */
    public boolean hasShop(UUID owner) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM shops WHERE owner=?")) {
            statement.setString(1, owner.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    /** Counts the player's currently active offers. */
    public int countListings(UUID seller) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM listings WHERE seller=? AND amount>0")) {
            statement.setString(1, seller.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        }
    }

    /** Persists a listing and returns its generated database identifier. */
    public long createListing(UUID seller, ItemStack item, int amount,
                              ItemStack paymentItem, int paymentPerItem) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO listings(seller,item,amount,payment_item,payment_per_item,created_at) VALUES(?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, seller.toString());
            statement.setBytes(2, item.serializeAsBytes());
            statement.setInt(3, amount);
            statement.setBytes(4, paymentItem.serializeAsBytes());
            statement.setInt(5, paymentPerItem);
            statement.setLong(6, System.currentTimeMillis());
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next()) throw new SQLException("SQLite did not return a listing id");
                return keys.getLong(1);
            }
        }
    }

    /**
     * Loads a single page of offers. Searches stream candidate rows rather than retaining
     * the whole marketplace in memory.
     */
    public ListingPage getListingsPage(UUID seller, String search, String sort,
                                       int requestedPage, int pageSize) throws SQLException {
        if (requestedPage < 0 || pageSize < 1) throw new IllegalArgumentException("Invalid page bounds");
        String order = switch (sort) {
            case "price_desc" -> "payment_per_item DESC, id ASC";
            case "newest" -> "created_at DESC, id DESC";
            default -> "payment_per_item ASC, id ASC";
        };
        String baseSql = "SELECT id,seller,item,amount,payment_item,payment_per_item FROM listings WHERE amount>0"
                + (seller == null ? "" : " AND seller=?");
        long offset = (long) requestedPage * pageSize;
        if (search == null || search.isBlank()) {
            long total = countMatchingListings(seller);
            int actualPage = boundedPage(requestedPage, total, pageSize);
            List<Listing> listings = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(baseSql + " ORDER BY " + order
                    + " LIMIT ? OFFSET ?")) {
                int parameter = 1;
                if (seller != null) statement.setString(parameter++, seller.toString());
                statement.setInt(parameter++, pageSize);
                statement.setLong(parameter, (long) actualPage * pageSize);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) listings.add(readListing(result));
                }
            }
            return new ListingPage(listings, total, actualPage);
        }

        List<Listing> page = new ArrayList<>(pageSize);
        long matches = 0;
        try (PreparedStatement statement = connection.prepareStatement(baseSql + " ORDER BY " + order)) {
            if (seller != null) statement.setString(1, seller.toString());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Listing listing = readListing(result);
                    if (!matches(listing.item(), search)) continue;
                    if (matches >= offset && page.size() < pageSize) page.add(listing);
                    matches++;
                }
            }
        }
        int actualPage = boundedPage(requestedPage, matches, pageSize);
        if (actualPage != requestedPage) {
            page.clear();
            long start = (long) actualPage * pageSize;
            long index = 0;
            try (PreparedStatement statement = connection.prepareStatement(baseSql + " ORDER BY " + order)) {
                if (seller != null) statement.setString(1, seller.toString());
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next() && page.size() < pageSize) {
                        Listing listing = readListing(result);
                        if (!matches(listing.item(), search)) continue;
                        if (index++ >= start) page.add(listing);
                    }
                }
            }
        }
        return new ListingPage(page, matches, actualPage);
    }

    private long countMatchingListings(UUID seller) throws SQLException {
        String sql = "SELECT COUNT(*) FROM listings WHERE amount>0" + (seller == null ? "" : " AND seller=?");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            if (seller != null) statement.setString(1, seller.toString());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("Could not count listings");
                return result.getLong(1);
            }
        }
    }

    private static int boundedPage(int requestedPage, long total, int pageSize) {
        long maxPage = Math.max(0, (total - 1) / pageSize);
        return (int) Math.min(requestedPage, maxPage);
    }

    /** One bounded result page and its total match count. */
    public record ListingPage(List<Listing> listings, long total, int page) {
        public ListingPage {
            listings = List.copyOf(listings);
        }
    }

    public Listing findListing(long id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id,seller,item,amount,payment_item,payment_per_item FROM listings WHERE id=? AND amount>0")) {
            statement.setLong(1, id);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readListing(result) : null;
            }
        }
    }

    /** Atomically reserves the requested product units. */
    public Listing reserve(long id, int amount) throws SQLException {
        connection.setAutoCommit(false);
        try {
            Listing listing;
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id,seller,item,amount,payment_item,payment_per_item FROM listings WHERE id=? AND amount>=?")) {
                select.setLong(1, id);
                select.setInt(2, amount);
                try (ResultSet result = select.executeQuery()) {
                    if (!result.next()) {
                        connection.rollback();
                        return null;
                    }
                    listing = readListing(result);
                }
            }
            int remaining = listing.amount() - amount;
            try (PreparedStatement update = connection.prepareStatement(
                    remaining == 0 ? "DELETE FROM listings WHERE id=? AND amount>=?"
                            : "UPDATE listings SET amount=? WHERE id=? AND amount>=?")) {
                if (remaining == 0) {
                    update.setLong(1, id);
                    update.setInt(2, amount);
                } else {
                    update.setInt(1, remaining);
                    update.setLong(2, id);
                    update.setInt(3, amount);
                }
                if (update.executeUpdate() != 1) {
                    connection.rollback();
                    return null;
                }
            }
            connection.commit();
            return new Listing(listing.id(), listing.seller(), listing.item(), amount,
                    listing.paymentItem(), listing.paymentPerItem());
        } catch (Exception exception) {
            connection.rollback();
            if (exception instanceof SQLException sqlException) throw sqlException;
            throw new SQLException("Could not reserve listing", exception);
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /** Restores stock after a failed payment. */
    public boolean restore(Listing reserved) throws SQLException {
        connection.setAutoCommit(false);
        try {
            boolean mailed = false;
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE listings SET amount=amount+? WHERE id=?")) {
                update.setInt(1, reserved.amount());
                update.setLong(2, reserved.id());
                if (update.executeUpdate() == 0) {
                    if (hasShop(reserved.seller())) {
                        try (PreparedStatement insert = connection.prepareStatement(
                                "INSERT INTO listings(id,seller,item,amount,payment_item,payment_per_item,created_at) "
                                        + "VALUES(?,?,?,?,?,?,?)")) {
                            insert.setLong(1, reserved.id());
                            insert.setString(2, reserved.seller().toString());
                            insert.setBytes(3, reserved.item().serializeAsBytes());
                            insert.setInt(4, reserved.amount());
                            insert.setBytes(5, reserved.paymentItem().serializeAsBytes());
                            insert.setInt(6, reserved.paymentPerItem());
                            insert.setLong(7, System.currentTimeMillis());
                            insert.executeUpdate();
                        }
                    } else {
                        storeMail(reserved.seller(), reserved.item(), reserved.amount());
                        mailed = true;
                    }
                }
            }
            connection.commit();
            return mailed;
        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /** Adds completed-sale totals to the seller's persistent statistics. */
    public void completeSale(UUID seller, int amount) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE shops SET sold_count=sold_count+? WHERE owner=?")) {
            statement.setInt(1, amount);
            statement.setString(2, seller.toString());
            statement.executeUpdate();
        }
    }

    /** Stores items for an offline player. */
    public void storeMail(UUID player, ItemStack item, int amount) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO item_mail(player,item,amount) VALUES(?,?,?)")) {
            statement.setString(1, player.toString());
            statement.setBytes(2, item.serializeAsBytes());
            statement.setInt(3, amount);
            statement.executeUpdate();
        }
    }

    /** Stores payment items for an offline seller and remembers who paid them. */
    public void storePaymentMail(UUID player, ItemStack item, int amount, String sender) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO item_mail(player,item,amount,mail_type,sender) VALUES(?,?,?,'PAYMENT',?)")) {
            statement.setString(1, player.toString());
            statement.setBytes(2, item.serializeAsBytes());
            statement.setInt(3, amount);
            statement.setString(4, sender);
            statement.executeUpdate();
        }
    }

    /** Atomically removes and returns all pending item deliveries for a player. */
    public List<MailItem> claimMail(UUID player) throws SQLException {
        connection.setAutoCommit(false);
        try {
            List<MailItem> mail = new ArrayList<>();
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id,item,amount,mail_type,sender FROM item_mail WHERE player=? ORDER BY id")) {
                select.setString(1, player.toString());
                try (ResultSet result = select.executeQuery()) {
                    while (result.next()) {
                        ids.add(result.getLong("id"));
                        mail.add(new MailItem(ItemStack.deserializeBytes(result.getBytes("item")),
                                result.getInt("amount"), result.getString("mail_type"),
                                result.getString("sender")));
                    }
                }
            }
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM item_mail WHERE id=?")) {
                for (long id : ids) {
                    delete.setLong(1, id);
                    delete.addBatch();
                }
                delete.executeBatch();
            }
            connection.commit();
            return mail;
        } catch (Exception exception) {
            connection.rollback();
            if (exception instanceof SQLException sqlException) throw sqlException;
            throw new SQLException("Could not claim item mail", exception);
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /** Removes a listing, optionally requiring it to belong to a specific seller. */
    public Listing removeListing(long id, UUID sellerOrNull) throws SQLException {
        connection.setAutoCommit(false);
        try {
            String sql = "SELECT id,seller,item,amount,payment_item,payment_per_item FROM listings WHERE id=?"
                    + (sellerOrNull == null ? "" : " AND seller=?");
            Listing listing;
            try (PreparedStatement select = connection.prepareStatement(sql)) {
                select.setLong(1, id);
                if (sellerOrNull != null) select.setString(2, sellerOrNull.toString());
                try (ResultSet result = select.executeQuery()) {
                    if (!result.next()) {
                        connection.rollback();
                        return null;
                    }
                    listing = readListing(result);
                }
            }
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM listings WHERE id=?")) {
                delete.setLong(1, id);
                delete.executeUpdate();
            }
            connection.commit();
            return listing;
        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /** Deletes a shop and returns every listing so its escrow can be refunded. */
    public List<Listing> deleteShop(UUID owner) throws SQLException {
        connection.setAutoCommit(false);
        try {
            List<Listing> removed = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id,seller,item,amount,payment_item,payment_per_item FROM listings WHERE seller=?")) {
                select.setString(1, owner.toString());
                try (ResultSet result = select.executeQuery()) {
                    while (result.next()) removed.add(readListing(result));
                }
            }
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM shops WHERE owner=?")) {
                delete.setString(1, owner.toString());
                delete.executeUpdate();
            }
            connection.commit();
            return removed;
        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static Listing readListing(ResultSet result) throws SQLException {
        try {
            return new Listing(result.getLong("id"), UUID.fromString(result.getString("seller")),
                    ItemStack.deserializeBytes(result.getBytes("item")), result.getInt("amount"),
                    ItemStack.deserializeBytes(result.getBytes("payment_item")),
                    result.getInt("payment_per_item"));
        } catch (IllegalArgumentException exception) {
            throw new SQLException("Invalid item data in listing " + result.getLong("id"), exception);
        }
    }

    private static boolean matches(ItemStack item, String query) {
        String normalized = query.toLowerCase(Locale.ROOT).replace(' ', '_');
        String material = item.getType().name().toLowerCase(Locale.ROOT);
        String display = item.hasItemMeta() && item.getItemMeta().hasDisplayName()
                ? item.getItemMeta().getDisplayName().toLowerCase(Locale.ROOT) : "";
        return material.contains(normalized) || display.contains(query.toLowerCase(Locale.ROOT));
    }

    /** Closes the SQLite connection. */
    @Override
    public void close() throws SQLException {
        if (connection != null && !connection.isClosed()) connection.close();
    }

    /** Items awaiting delivery when their owner next joins. */
    public record MailItem(ItemStack item, int amount, String type, String sender) {
        public MailItem {
            item = item.clone();
        }

        @Override
        public ItemStack item() {
            return item.clone();
        }
    }

    private record LegacyRefund(UUID player, ItemStack item, int amount) {
    }
}

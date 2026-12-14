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
                    CREATE TABLE IF NOT EXISTS listings (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        seller TEXT NOT NULL REFERENCES shops(owner) ON DELETE CASCADE,
                        item BLOB NOT NULL,
                        amount INTEGER NOT NULL CHECK(amount > 0),
                        price REAL NOT NULL CHECK(price > 0),
                        created_at INTEGER NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS item_mail (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        player TEXT NOT NULL,
                        item BLOB NOT NULL,
                        amount INTEGER NOT NULL CHECK(amount > 0)
                    )
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS listings_seller_idx ON listings(seller)");
            statement.execute("CREATE INDEX IF NOT EXISTS listings_amount_idx ON listings(amount)");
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
    public long createListing(UUID seller, ItemStack item, int amount, double price) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO listings(seller,item,amount,price,created_at) VALUES(?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, seller.toString());
            statement.setBytes(2, item.serializeAsBytes());
            statement.setInt(3, amount);
            statement.setDouble(4, price);
            statement.setLong(5, System.currentTimeMillis());
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next()) throw new SQLException("SQLite did not return a listing id");
                return keys.getLong(1);
            }
        }
    }

    /** Loads active offers, optionally filtered by seller and item search text. */
    public List<Listing> getListings(UUID seller, String search, String sort) throws SQLException {
        String order = switch (sort) {
            case "price_desc" -> "price DESC, id ASC";
            case "newest" -> "created_at DESC, id DESC";
            default -> "price ASC, id ASC";
        };
        String sql = "SELECT id,seller,item,amount,price FROM listings WHERE amount>0"
                + (seller == null ? "" : " AND seller=?") + " ORDER BY " + order;
        List<Listing> listings = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            if (seller != null) statement.setString(1, seller.toString());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Listing listing = readListing(result);
                    if (search == null || matches(listing.item(), search)) listings.add(listing);
                }
            }
        }
        return listings;
    }

    public Listing findListing(long id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id,seller,item,amount,price FROM listings WHERE id=? AND amount>0")) {
            statement.setLong(1, id);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readListing(result) : null;
            }
        }
    }

    /** Atomically reserves the requested stock and its proportional total price. */
    public Listing reserve(long id, int amount) throws SQLException {
        connection.setAutoCommit(false);
        try {
            Listing listing;
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id,seller,item,amount,price FROM listings WHERE id=? AND amount>=?")) {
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
            double reservedPrice = listing.price() * amount / listing.amount();
            try (PreparedStatement update = connection.prepareStatement(
                    remaining == 0 ? "DELETE FROM listings WHERE id=? AND amount>=?"
                            : "UPDATE listings SET amount=?, price=price-? WHERE id=? AND amount>=?")) {
                if (remaining == 0) {
                    update.setLong(1, id);
                    update.setInt(2, amount);
                } else {
                    update.setInt(1, remaining);
                    update.setDouble(2, reservedPrice);
                    update.setLong(3, id);
                    update.setInt(4, amount);
                }
                if (update.executeUpdate() != 1) {
                    connection.rollback();
                    return null;
                }
            }
            connection.commit();
            return new Listing(listing.id(), listing.seller(), listing.item(), amount, reservedPrice);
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
                    "UPDATE listings SET amount=amount+?, price=price+? WHERE id=?")) {
                update.setInt(1, reserved.amount());
                update.setDouble(2, reserved.price());
                update.setLong(3, reserved.id());
                if (update.executeUpdate() == 0) {
                    if (hasShop(reserved.seller())) {
                        try (PreparedStatement insert = connection.prepareStatement(
                                "INSERT INTO listings(id,seller,item,amount,price,created_at) VALUES(?,?,?,?,?,?)")) {
                            insert.setLong(1, reserved.id());
                            insert.setString(2, reserved.seller().toString());
                            insert.setBytes(3, reserved.item().serializeAsBytes());
                            insert.setInt(4, reserved.amount());
                            insert.setDouble(5, reserved.price());
                            insert.setLong(6, System.currentTimeMillis());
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
    public void completeSale(UUID seller, int amount, double value) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE shops SET sold_count=sold_count+?, sold_value=sold_value+? WHERE owner=?")) {
            statement.setInt(1, amount);
            statement.setDouble(2, value);
            statement.setString(3, seller.toString());
            statement.executeUpdate();
        }
    }

    /** Stores a refund for an offline player. */
    public void storeMail(UUID player, ItemStack item, int amount) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO item_mail(player,item,amount) VALUES(?,?,?)")) {
            statement.setString(1, player.toString());
            statement.setBytes(2, item.serializeAsBytes());
            statement.setInt(3, amount);
            statement.executeUpdate();
        }
    }

    /** Atomically removes and returns all pending item refunds for a player. */
    public List<MailItem> claimMail(UUID player) throws SQLException {
        connection.setAutoCommit(false);
        try {
            List<MailItem> mail = new ArrayList<>();
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id,item,amount FROM item_mail WHERE player=? ORDER BY id")) {
                select.setString(1, player.toString());
                try (ResultSet result = select.executeQuery()) {
                    while (result.next()) {
                        ids.add(result.getLong("id"));
                        mail.add(new MailItem(ItemStack.deserializeBytes(result.getBytes("item")),
                                result.getInt("amount")));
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
            String sql = "SELECT id,seller,item,amount,price FROM listings WHERE id=?"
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
                    "SELECT id,seller,item,amount,price FROM listings WHERE seller=?")) {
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
                    result.getDouble("price"));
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

    /** A persisted refund waiting for its owner to log in. */
    public record MailItem(ItemStack item, int amount) {
        public MailItem {
            item = item.clone();
        }

        @Override
        public ItemStack item() {
            return item.clone();
        }
    }
}

# PlayerShop

PlayerShop is a Paper marketplace plugin for Minecraft 26.3. Players create a shop with
`/shop create`, open `/shop manage`, and create a listing entirely through the inventory GUI:
select a product from a paginated catalog of all Minecraft items, adjust its quantity, choose any item as payment, set the
payment-item count per product unit, and confirm the offer. Players browse,
search, sort, and buy listings through `/shop` or `/shop list`.

## Requirements

- Paper 26.3 and Java 25

## Build

From the project directory, run:

```sh
mvn clean package
```

The shaded plugin JAR is `target/PlayerShop.jar`. Paper API is provided by the server;
SQLite JDBC is included in the JAR. No Vault or economy plugin is required.

GitHub Actions builds this JAR on every push and pull request. Download it from the
successful workflow run under **Actions → Build PlayerShop → Artifacts → PlayerShop**.

## Install

1. Copy `target/PlayerShop.jar` into the server's `plugins` directory.
2. Start the Paper 26.3 server once to create `plugins/PlayerShop/config.yml` and the SQLite database.
3. Configure messages and GUI options, then run `/shop reload` or restart the server.

## Commands and permissions

| Command | Description |
| --- | --- |
| `/shop` | Open the marketplace |
| `/shop create` | Create your shop |
| `/shop manage` | Manage your offers |
| `/shop delete` | Delete your shop; unsold items are returned |
| `/shop list` | Browse offers |
| `/shop search <item>` | Search offers by material or custom display name |
| `/shop reload` | Reload configuration |
| `/shop admin remove <id>` | Remove and refund an offer |
| `/shop admin delete <player>` | Delete a cached player's shop and refund offers |

`playershop.use` and `playershop.create` are granted by default. `playershop.admin` and
`playershop.reload` default to operators. Admin refunds for offline owners are persisted
and delivered when they next join.

## Data and transaction behavior

SQLite data is stored in `plugins/PlayerShop/playershop.db`. ItemStack's byte
serialization preserves item metadata, including custom names, lore, enchantments, and
other item data for both products and payment items. Any item available in the seller's
inventory can be selected as currency, including dirt, diamonds, and netherite items.
Product selection uses the matching item from the seller's inventory, so damaged tools
and enchanted items can be listed with their metadata intact. Marketplace offers display
the item's current durability and enchantments to buyers.
Payment is a positive whole number of the selected currency item per product unit; buyers
can purchase partial quantities. Database work runs on a dedicated single-thread executor;
inventory changes run on the server thread. SQLite transactions serialize stock reservations,
so simultaneous purchases cannot both purchase the same units. If a payment cannot be
persisted for an offline seller, the buyer's payment is returned and the reserved stock restored.
When upgrading from the earlier Vault-based build, existing listings are removed and their
escrowed products are sent to the owners' pending item deliveries; old money prices cannot
be converted into item prices automatically.

Marketplace and shop-management screens load only the requested page from SQLite. Item
searches scan candidates asynchronously and retain only the matching page in memory.

The GUI size must be a chest size from 27 to 54 slots in increments of 9. Invalid values
fall back to 54. Marketplace inventory controls use the final row; the configured
`offers-per-page` value is capped to the remaining slots. Item prices must be whole numbers
greater than zero.

The marketplace shows seller, available stock, and the payment item count per product
unit on each offer. The listing setup uses GUI controls for quantity adjustments, a review
screen, and explicit confirmation before escrow. Its control row keeps paging, active
search, sorting, and shop management visible; the shop and item-selection screens use the
same layout. Empty searches and empty shops show an in-GUI hint instead of relying on a chat message.
Sellers receive a configurable chat notification when payment items arrive. If they were
offline, the notification is sent when the stored payment is delivered after they join.

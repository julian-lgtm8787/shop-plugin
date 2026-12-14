# PlayerShop

PlayerShop is a Paper marketplace plugin for Minecraft 26.3. Players create a shop with
`/shop create`, open `/shop manage`, select an item from their inventory, and enter the
quantity and total price in chat. Players browse, search, sort, and buy listings through
`/shop` or `/shop list`.

## Requirements

- Paper 26.3 and Java 25
- Vault and a Vault-compatible economy plugin

## Build

From the project directory, run:

```sh
mvn clean package
```

The shaded plugin JAR is `target/PlayerShop.jar`. Paper API and Vault are provided by the
server and are not bundled; SQLite JDBC is included in the JAR.

## Install

1. Install Vault and an economy provider compatible with Vault.
2. Copy `target/PlayerShop.jar` into the server's `plugins` directory.
3. Start the Paper 26.3 server once to create `plugins/PlayerShop/config.yml` and the SQLite database.
4. Configure messages and GUI options, then run `/shop reload` or restart the server.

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
other item data. Database work runs on a dedicated single-thread executor; inventory and
Vault operations run on the server thread. SQLite transactions serialize stock reservations,
so simultaneous purchases cannot both purchase the same units. If a Vault operation fails,
the plugin attempts a compensating refund and restores the reserved stock; refund failures
are logged as critical errors.

The GUI size must be a chest size from 27 to 54 slots in increments of 9. Invalid values
fall back to 54. Marketplace inventory controls use the final row; the configured
`offers-per-page` value is capped to the remaining slots. Prices are total listing prices
and must be finite and greater than zero.

The marketplace shows seller, available stock, total price, and per-item price on each
offer. Its control row keeps paging, active search, sorting, and shop management visible;
the shop and item-selection screens use the same layout. Empty searches and empty shops
show an in-GUI hint instead of relying on a chat message.

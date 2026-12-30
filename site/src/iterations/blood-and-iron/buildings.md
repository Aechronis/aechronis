# Buildings

See the [buildings overview](../../buildings.md) for submissions, passive and active buildings, and production timing.

## Passive buildings

Passive buildings add resources to your town's income every hour.

### Farm

Farms produce food.

| Tier | Food per hour |
| :--: | :-- |
| 1 | 1 Wheat, 1 Beef |
| 2 | 2 Wheat, 2 Beef, 1 Carrot |
| 3 | 3 Wheat, 3 Beef, 2 Carrots, 1 Potato |

### Port

Ports produce fish and let you teleport to any port within range owned by your town, your nation or an ally, or to a public port. Range depends on the tier of the port you leave from. Ports must be built within 2 chunks of your territory's edge.

| Tier | Teleport range | Fish per hour |
| :--: | --: | :-- |
| 1 | 2500 blocks | 1 Cod |
| 2 | 5000 blocks | 2 Cod, 1 Salmon |
| 3 | 10000 blocks | 3 Cod, 2 Salmon, 1 Tropical Fish |

## Active buildings

Factories run by themselves: they need no materials and nobody has to start them. The town's leader or an officer picks what a factory makes in `/t buildings`, and every **6 hours** it drops that and starts again. Until someone picks, it makes the first item on its list. Switching does not interrupt the current run; the new pick is made from the next one. A higher factory tier offers more to pick from, and everything from a lower tier stays available.

`/factories` lists every factory that is producing, soonest first. Click one to get its location in chat. With Xaero's Minimap you get a waypoint instead: press **Add** in chat to save it.

::: warning Raidable
Finished items drop on the ground at the factory and never despawn. Anyone who reaches the factory can take them, so defend it. The whole server is told where a factory is 30, 20 and 10 minutes before it finishes. A beacon beam marks the factory during the last hour: red for weaponry, blue for armoury, green for archery, yellow for stables and purple for siege, darker at higher factory tiers.
:::

The numbers below are how many items one run drops; a dash means the tier does not offer it. A factory in a [tiered territory](#territory-tier-bonus) drops more.

### Weaponry factory

Produces Sharpness books for melee weapons.

| Book | Tier 1 | Tier 2 | Tier 3 |
| :-- | --: | --: | --: |
| Sharpness I | 1 | 2 | 3 |
| Sharpness II | - | 1 | 2 |
| Sharpness III | - | - | 1 |

### Armoury factory

Produces Protection books for armor. Each has 4 charges, enough for a full set.

| Book | Tier 1 | Tier 2 | Tier 3 |
| :-- | --: | --: | --: |
| Protection I | 1 | 2 | 3 |
| Protection II | - | 1 | 2 |
| Protection III | - | - | 1 |

### Archery factory

Produces Power books for bows.

| Book | Tier 1 | Tier 2 | Tier 3 |
| :-- | --: | --: | --: |
| Power I | 1 | 2 | 3 |
| Power II | - | 1 | 2 |
| Power III | - | - | 1 |

### Stables

Raise horses, dropped as spawn eggs. A horse needs a saddle to ride.

| Horse | Tier 1 | Tier 2 | Tier 3 | Speed | Health | Jumping |
| :-- | --: | --: | --: | --: | --: | :-- |
| Shire | 1 | 2 | 3 | 9.5 blocks/s | 40 | Normal |
| Arabian | - | 1 | 2 | 13 blocks/s | 30 | Best |
| Thoroughbred | - | - | 1 | 15 blocks/s | 30 | Cannot jump |

### Siege factory

Builds [siege engines](./vehicle-guide.md). They get no territory tier bonus.

| Vehicle | Tier 1 | Tier 2 | Tier 3 |
| :-- | --: | --: | --: |
| Battering ram | 1 | 1 | 1 |
| Ballista | - | 1 | 1 |
| Catapult | - | - | 1 |

### Territory tier bonus

The [tier of the territory](../../territory-tiers.md) a factory stands in multiplies what it drops. The tier counts at the moment the items drop.

| Territory tier | Drops |
| :--: | --: |
| None or 1 | 1× |
| 2 or 3 | 2× |
| 4 or 5 | 3× |
| 6 or 7 | 4× |
| 8 or 9 | 5× |
| 10 | 6× |

## Enchanting

Open your inventory, pick up a book and click the weapon or armor piece with it. Each use takes one charge, and a book with no charges left is gone. No anvil or experience is needed, and a higher book replaces a lower one.

| Enchantment | Each level |
| :-- | :-- |
| Sharpness | 7% more melee damage |
| Protection | 1.7% less damage taken per armor piece, 6.8% for a full set |
| Power | 7% more bow damage |

A full set of Protection cancels a Sharpness or Power of the same level.

# Blood and Iron

Medieval PvP iteration.

## Layout

All paths are under `src/main/kotlin/net/aechronis/server/`.

| File | Holds |
| --- | --- |
| `weapons/<Weapon>.kt` | One weapon: its stats and its own behaviour |
| `weapons/Weapons.kt` | The registration list and shared text helpers |
| `weapons/Ranged.kt` | Bow builder, ranged damage and armor set bonus |
| `items/Bandage.kt` | The bandage: its stats and healing |
| `items/EnchantBooks.kt` | Enchanted books factories drop, and putting one on gear |
| `constants/Armor.kt` | Armor stats |
| `constants/Factories.kt` | Active factories: what each tier offers and how long a run takes |
| `BloodAndIronModule.kt` | Registration, player health, event wiring |

**New weapon:** add `weapons/<Weapon>.kt` and one line in `weapons/Weapons.kt`.

**Behaviour** (bracing, throw limits) stays in the weapon's file, as a function the
module calls with one line in `initialize`.

## Conventions

- Damage is total attack damage, before armor.
- Melee cooldown is written `attackSpeed = 1 / seconds`. A vanilla sword is 0.625 seconds. The tooltip shows seconds.
- Reach is in blocks (`reach`, default 3).
- Ranged draw time is `drawMillis`.
- Durability is undecided: each weapon file has one `DURABILITY:` line, and everything is unbreakable.
- Players have 40 HP. Armor uses vanilla math. Speed penalties are per piece and add up to
  -25% (heavy); medium and light have none, and there is no separate set penalty.
- A full heavy set takes 25% less projectile damage, after armor.
- Balance target: a longsword kills full heavy armor in 12 critical hits. `HitsToKillTest` holds the hit counts.

## Combat test

Start the server with `TEST_TOWNS=TownA,TownB` to make every player without a town pick one of those two existing towns
on join. They can change towns with `/town join`, or `/town leave` and pick again, once a minute. `/town kick` is off.
Staff with the `*` permission do not get the dialog but can use `/town join`. Without the variable nothing changes.

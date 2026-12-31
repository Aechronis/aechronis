// Run from any directory with: node site/scripts/sync-vehicles.mjs
import { mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { compact, exportItemModel } from './export-item-model.mjs'
import { callArguments, constructorDefaults, definitions, displayName, namedArguments, number, splitArguments, string, stripComments } from '../../tools/kotlin-source.cjs'
import { ammunitionNames, defaultsFor, readConstants } from '../../tools/combat-source.cjs'

const site = fileURLToPath(new URL('../', import.meta.url))
const modules = join(site, '../modules')
const types = ['Car', 'Boat', 'Tank', 'Plane', 'Drone', 'Cannon', 'AutomaticFieldPiece', 'BatteringRam', 'Balloon', 'Airship']
const fieldPieces = ['Cannon', 'AutomaticFieldPiece']
const catalogues = {}
const read = path => readFileSync(path, 'utf8')
const flying = ['Balloon', 'Airship']
// A seat's role is its second string literal, in VehicleSeat("id", "Role", ...) and crewSeat(scale, "id", "Role", ...).
const seatRole = (expression, label) => string(expression.match(/"(?:\\.|[^"\\])*"/g)?.[1], label)
const format = value => Number(value.toFixed(3)).toString()

function constructorArgs(expression, type) {
  const match = expression?.match(new RegExp(`^${type}\\s*\\(`))
  if (!match) throw new Error(`Expected ${type} constructor: ${expression}`)
  return callArguments(expression, match[0].length - 1)
}

function modelScale(expression, source, label) {
  if (/^\w+$/.test(expression)) {
    const code = stripComments(source)
    const match = code.match(new RegExp(`\\bval\\s+${expression}\\s*=\\s*Vec\\s*\\(`))
    if (!match) throw new Error(`Missing model scale: ${expression}`)
    expression = `Vec(${callArguments(code, match.index + match[0].length - 1)})`
  }
  const axes = splitArguments(constructorArgs(expression, 'Vec')).map(value => number(value, label))
  if (axes.length !== 3 || axes.some(value => value <= 0)) throw new Error(`Invalid model scale: ${label}`)
  return axes
}

for (const entry of readdirSync(join(modules, 'iterations'), { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
  if (!entry.isDirectory() || entry.name.startsWith('.')) continue
  const iterationId = entry.name
  const iteration = join(modules, 'iterations', iterationId)
  const constants = readConstants(iteration, [...types, 'Ammo', 'Gun'])
  const vehicles = constants.filter(({ type }) => types.includes(type))
  if (!vehicles.length) continue
  const ammoNames = ammunitionNames(constants)
  const guns = new Map(constants.filter(({ type }) => type === 'Gun').map(({ owner, key, args }) => [`${owner}.${key}`, args]))
  const output = join(site, 'src/public/iterations', iterationId, 'vehicles')
  rmSync(output, { recursive: true, force: true })
  mkdirSync(output, { recursive: true })
  const catalogue = []
  const ids = new Set()
  for (const { type, args, source, owner } of vehicles) {
    const id = string(args.name, 'vehicle name')
    // Field pieces may borrow a Gun declared beside them in the same object.
    const localGuns = new Map(definitions(source, ['Gun']).map(({ key, args }) => [key, args]))
    const mountedGun = type === 'AutomaticFieldPiece' ? localGuns.get(args.gun) ?? guns.get(args.gun) : null
    if (type === 'AutomaticFieldPiece' && !mountedGun) throw new Error(`Unknown mounted gun: ${args.gun}`)
    const itemName = args.itemName?.match(/^(\w+)\.itemName$/) ? localGuns.get(args.itemName.split('.')[0])?.itemName : args.itemName
    if (!/^[a-z0-9_-]+$/.test(id) || ids.has(id)) throw new Error(`Invalid or duplicate vehicle ID: ${iterationId}/${id}`)
    ids.add(id)
    if (flying.includes(type)) {
      const objects = join(iteration, 'src/main/kotlin/net/aechronis/server/objects')
      const defaults = { ...constructorDefaults(read(join(objects, 'Balloon.kt')), 'Balloon'), ...(type === 'Airship' ? constructorDefaults(read(join(objects, 'Airship.kt')), 'Airship') : {}) }
      const value = field => args[field] ?? defaults[field]
      const stats = []
      const add = (label, value) => stats.push({ label, value: String(value) })
      add('Type', type)
      add('Health', number(splitArguments(constructorArgs(args.health, 'Health'))[0], `${id}/health`))
      if (type === 'Airship') add('Top speed', `${format(number(value('maxSpeed'), `${id}/maxSpeed`) * 20)} blocks/s`)
      add('Climb speed', `${format(number(value('climbSpeed'), `${id}/climbSpeed`) * 20)} blocks/s`)
      add('Descent speed', `${format(number(value('descentSpeed'), `${id}/descentSpeed`) * 20)} blocks/s`)
      const seats = [value('seat'), ...(type === 'Airship' ? [value('helmSeat')] : [])]
      add('Crew seats', seats.length)
      add('Crew positions', seats.map(seat => seatRole(seat, `${id}/seat`)).join(', '))
      // The item model is the assembled vehicle; the in-game body leaves out propellers and rudders.
      const [namespace, modelId] = string(args.itemModel ?? `"aechronis:${id}"`, `${id}/itemModel`).split(':')
      exportItemModel(join(iteration, 'resource-pack/assets', namespace), modelId, output, id)
      catalogue.push({ id, name: displayName(itemName), stats, model: `/iterations/${iterationId}/vehicles/${id}.json` })
      continue
    }
    const defaults = defaultsFor(type, source, iteration)
    const value = field => args[field] ?? defaults[field]
    const stat = field => number(value(field), `${id}/${field}`)
    const armament = type === 'Boat' && args.armament && args.armament !== 'null'
      ? { ...defaultsFor('BoatArmament', source, iteration), ...namedArguments(constructorArgs(args.armament, 'BoatArmament')) }
      : null
    const stats = []
    const add = (label, value) => stats.push({ label, value: String(value) })
    const ram = type === 'BatteringRam'
    const siege = args.siege ? namedArguments(constructorArgs(args.siege, 'SiegeImpact')) : null
    add('Type', ram || siege ? 'Siege engine' : fieldPieces.includes(type) ? 'Field piece' : armament ? 'Armed boat' : type)
    const health = type === 'Drone' ? stat('health') : number(splitArguments(constructorArgs(args.health, 'Health'))[0], `${id}/health`)
    add('Health', health)
    const speedField = type === 'Plane' ? 'speed' : fieldPieces.includes(type) ? 'moveSpeed' : 'maxSpeed'
    const speeds = ram
      ? splitArguments(constructorArgs(value('speedByCrew'), 'listOf')).map(speed => number(speed, `${id}/speedByCrew`))
      : [stat(speedField)]
    add('Top speed', `${speeds.map(speed => format(speed * 20)).join(' / ')} blocks/s`)
    let crewSeats = 0
    if (type !== 'Drone') {
      const crew = type === 'Boat'
        ? [value('helmSeat'), ...(armament ? splitArguments(constructorArgs(armament.weapons, 'listOf')) : [])]
        : splitArguments(constructorArgs(value('seats'), 'listOf'))
      const roles = crew.map(expression => {
        if (expression.startsWith('BoatWeapon')) return string(namedArguments(constructorArgs(expression, 'BoatWeapon')).name, `${id}/crew`)
        const fields = splitArguments(constructorArgs(expression, 'VehicleSeat'))
        const named = namedArguments(constructorArgs(expression, 'VehicleSeat'))
        return string(named.name ?? fields[1], `${id}/crew`)
      })
      crewSeats = crew.length
      add('Crew seats', crewSeats)
      add('Crew positions', roles.join(', '))
    }
    if (type === 'Car' || type === 'Tank') add('Maximum climb', `${format(stat('maxClimbHeight'))} blocks`)
    if (mountedGun) {
      const ammo = ammoNames.get(mountedGun.ammo)
      if (!ammo) throw new Error(`Unknown ammunition: ${mountedGun.ammo}`)
      add('Ammunition', ammo)
      add('Capacity', number(args.maxAmmo ?? mountedGun.maxAmmo, `${id}/maxAmmo`))
      add('Armament', displayName(mountedGun.itemName))
      add('Gun damage', number(mountedGun.damage, `${id}/gun damage`))
      add('Gun fire rate', `${Math.round(60_000 / number(mountedGun.cooldown, `${id}/gun cooldown`))} RPM`)
      add('Reload time', `${format(number(mountedGun.reloadTime, `${id}/reloadTime`) / 1000)} s`)
    } else if (armament) {
      const ammo = ammoNames.get(armament.ammo)
      if (!ammo) throw new Error(`Unknown ammunition: ${armament.ammo}`)
      add('Ammunition', ammo)
      add('Capacity per gun station', number(armament.maxAmmo, `${id}/maxAmmo`))
    } else if (value('ammo')) {
      const ammo = ammoNames.get(value('ammo')) ?? ammoNames.get(`${owner}.${value('ammo')}`)
      if (!ammo) throw new Error(`Unknown ammunition: ${value('ammo')}`)
      add('Ammunition', ammo)
      add('Capacity', stat('maxAmmo'))
    }
    if (ram) {
      add('Crew needed', crewSeats - speeds.length + 1)
      add('Damage to vehicles', stat('vehicleDamage'))
      add('Blocks broken', '3×3 without corners')
      add('Time between swings', `${format(stat('swingCooldown') / 1000)} s`)
    }
    if (type === 'Tank' || type === 'Cannon' || args.bomb) {
      let weapon = { ...defaults, ...args }
      if (args.bomb) {
        // Bomb defaults live alongside the Plane class.
        const planePath = join(modules, 'combat/src/main/kotlin/net/aechronis/combat/objects/Plane.kt')
        const bombDefaults = constructorDefaults(read(planePath), 'PlaneBombWeapon')
        weapon = { ...bombDefaults, ...namedArguments(constructorArgs(args.bomb, 'PlaneBombWeapon')) }
      }
      const n = field => number(weapon[field], `${id}/${field}`)
      if (!siege) add('Armament', args.bomb ? 'Bombs' : 'Cannon')
      if (siege) {
        add('Direct hit', 'Kills')
        add('Damage to vehicles', number(siege.vehicleDamage, `${id}/vehicleDamage`))
        add('Blocks broken', siege.blockOffsets ? '3×3×3' : 'None')
      }
      if (n('projectileExplosionRadius') > 0) {
        add(siege ? 'Splash damage' : 'Explosion damage', n('projectileExplosionDamage'))
        add(siege ? 'Splash radius' : 'Explosion radius', `${format(n('projectileExplosionRadius'))} blocks`)
      }
      add('Reload time', `${format(n('reloadTime') / 1000)} s`)
      add('Projectile range', `${format(n('projectileMaxRange'))} blocks`)
    }
    if (armament) {
      const weapons = splitArguments(constructorArgs(armament.weapons, 'listOf')).map(expression => {
        const weapon = namedArguments(constructorArgs(expression, 'BoatWeapon'))
        return { ...weapon, count: splitArguments(constructorArgs(weapon.muzzleOffsets, 'listOf')).length }
      })
      add('Gun stations', weapons.length)
      const batteries = new Map()
      for (const weapon of weapons) {
        const kind = string(weapon.model, `${id}/weapon model`).endsWith('-turret') ? 'Main' : 'Light'
        const values = ['projectileExplosionDamage', 'projectileExplosionRadius', 'reloadTime', 'projectileMaxRange']
          .map(field => number(weapon[field], `${id}/${field}`))
        const key = JSON.stringify([kind, ...values])
        const battery = batteries.get(key) ?? { kind, values, count: 0 }
        battery.count += weapon.count
        batteries.set(key, battery)
      }
      add('Armament', [...batteries.values()].map(({ kind, count }) => `${count} ${kind.toLowerCase()} ${count === 1 ? 'gun' : 'guns'}`).join(' + '))
      for (const { kind, values: [damage, radius, reloadTime, range] } of batteries.values()) {
        const prefix = batteries.size > 1 ? `${kind} gun ` : ''
        const label = text => prefix ? prefix + text.toLowerCase() : text
        add(label('Explosion damage'), damage)
        add(label('Explosion radius'), `${format(radius)} ${radius === 1 ? 'block' : 'blocks'}`)
        add(label('Reload time'), `${format(reloadTime / 1000)} s`)
        add(label('Projectile range'), `${format(range)} blocks`)
      }
    } else if (args.weapons) {
      for (const expression of splitArguments(constructorArgs(args.weapons, 'listOf'))) {
        const weapon = namedArguments(constructorArgs(expression, 'PlaneWeapon'))
        const gun = guns.get(weapon.gun)
        if (!gun) throw new Error(`Unknown mounted gun: ${weapon.gun}`)
        add('Armament', displayName(gun.itemName))
        const firingPoints = splitArguments(constructorArgs(weapon.firePoints, 'listOf')).length
        add('Gun damage', number(gun.damage, `${id}/gun damage`))
        add('Gun fire rate', `${firingPoints}× ${Math.round(60_000 / number(gun.cooldown, `${id}/gun cooldown`))} RPM`)
      }
    }
    if (type === 'Drone') {
      add('Control range', `${format(stat('maxRange'))} blocks`)
      add('Battery at full throttle', `${format(stat('batteryLifeTicks') / 20)} s`)
      if (args.projectileModel && args.projectileModel !== 'null') {
        add('Explosion damage', stat('explosionDamage'))
        add('Explosion radius', `${format(stat('explosionRadius'))} blocks`)
      }
    }
    // Boats use separate moving displays in game. Their inventory model retains
    // the assembled ship so catalogue previews include every paddle and gun.
    const previewModel = type === 'Boat' ? args.itemModel : args.model
    const model = previewModel ? string(previewModel, `${id}/model`) : `aechronis:${id}`
    const [namespace, modelId] = model.split(':')
    const pack = join(iteration, 'resource-pack/assets', namespace)
    const meshes = exportItemModel(pack, modelId, output, id)
    if (type === 'Boat' && args.modelScale) {
      const axes = modelScale(args.modelScale, source, `${id}/modelScale`)
      const min = [Infinity, Infinity, Infinity], max = [-Infinity, -Infinity, -Infinity]
      for (const mesh of meshes) {
        mesh.positions = mesh.positions.map((value, i) => {
          const axis = i % 3
          const metres = (value - 8) * axes[axis] / 16
          min[axis] = Math.min(min[axis], metres)
          max[axis] = Math.max(max[axis], metres)
          // The viewer fits each model to its frame; retain the actual proportions.
          return (value - 8) * axes[axis] / axes[2] + 8
        })
      }
      add('Length', `${format(max[2] - min[2])} blocks`)
      add('Overall width', `${format(max[0] - min[0])} blocks`)
      writeFileSync(join(output, `${id}.json`), compact({ meshes }))
    }
    if (type === 'Drone' && args.projectileModel && args.projectileModel !== 'null') {
      const [payloadNamespace, payloadId] = string(args.projectileModel, `${id}/payload`).split(':')
      const payload = exportItemModel(join(iteration, 'resource-pack/assets', payloadNamespace), payloadId, output, `${id}-payload`)
      const offset = splitArguments(constructorArgs(value('projectileMountOffset'), 'Vec')).map(v => number(v, `${id}/payload offset`))
      const scale = number(args.projectileScale ?? value('scale'), `${id}/payload scale`) / stat('scale')
      for (const mesh of payload) {
        mesh.positions = mesh.positions.map((v, i) => (v - 8) * scale + 8 + offset[i % 3] * 16 / stat('scale'))
        meshes.push(mesh)
      }
      writeFileSync(join(output, `${id}.json`), compact({ meshes }))
    }
    catalogue.push({ id, name: displayName(itemName), stats, model: `/iterations/${iterationId}/vehicles/${id}.json` })
  }
  catalogues[iterationId] = catalogue
  const pagePath = join(site, 'src/iterations', iterationId, 'vehicles.md')
  mkdirSync(dirname(pagePath), { recursive: true })
  writeFileSync(pagePath, `<!-- Generated by scripts/sync-vehicles.mjs; edit the generator to update this page. -->
<script setup>
import VehicleCatalogue from '../../../.vitepress/theme/VehicleCatalogue.vue'
</script>

# Vehicles

Right-click a vehicle to take a free crew seat. Your hotbar shows its crew positions:
press **1–9** to switch to an available seat, and **Shift** to leave. Drivers steer;
gunners operate their assigned weapons. Other riders can stand on the vehicle and move with it.

Remote drones retain their own control display and scrolling throttle.

<VehicleCatalogue iteration="${iterationId}" />
`)
  console.log(`Exported ${catalogue.length} vehicles and their current stats for ${iterationId}.`)
}
writeFileSync(join(site, '.vitepress/theme/vehicles.json'), JSON.stringify(catalogues, null, 2) + '\n')

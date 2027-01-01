// Run from any directory with: node site/scripts/sync-weapons.mjs
// Export only static weapon geometry; authoring helpers and animations stay in Blockbench.
import { copyFileSync, readFileSync, writeFileSync, mkdirSync, readdirSync, rmSync, existsSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import { compact, exportItemModel } from './export-item-model.mjs'
import { boolean, callArguments, constantValue, displayName, namedArguments, number, splitArguments, string, stripComments } from '../../tools/kotlin-source.cjs'
import { ammunitionNames, defaultsFor, readConstants } from '../../tools/combat-source.cjs'

// Medieval iterations keep one weapon per file in weapons/ instead of constants/.
function readWeaponFiles(iteration) {
  const directory = join(iteration, 'src/main/kotlin/net/aechronis/server/weapons')
  if (!existsSync(directory)) return []
  return readdirSync(directory).filter(file => file.endsWith('.kt')).sort().flatMap(file => {
    const source = stripComments(readFileSync(join(directory, file), 'utf8'))
    const match = source.match(/\bval\s+\w+(?:\s*:\s*\w+)?\s*=\s*(?:object\s*:\s*)?(Melee|Throwable|Item|bow)\s*\(/)
    if (!match) return []
    const body = callArguments(source, match.index + match[0].length - 1)
    const args = namedArguments(body)
    const positional = splitArguments(body)
    const id = string(args.name ?? positional[0], `${file} name`)
    const weapon = {
      id,
      name: args.label ? string(args.label, `${id} label`) : displayName(args.itemName ?? positional[1]),
      // Lore lines in [brackets] and ability("...") calls are what the tooltip says the weapon does.
      abilities: [...source.matchAll(/ability\(("[^"$]*")\)|line\("\[([^\]"$]+)\]"/g)].map(m => m[2] ?? string(m[1], id)),
    }
    const melee = match[1] === 'Melee' ? args
      : args.melee && namedArguments(callArguments(args.melee, args.melee.indexOf('(')))
    if (melee) {
      const [, over, seconds] = melee.attackSpeed.match(/^([\d.]+)\s*\/\s*([\d.]+)$/) ?? []
      weapon.damage = number(melee.damage, `${id}/damage`)
      weapon.attackSpeed = Number((over ? over / seconds : number(melee.attackSpeed, `${id}/attackSpeed`)).toFixed(2))
      if (melee.knockback) weapon.knockback = number(melee.knockback, `${id}/knockback`)
      if (melee.reach) weapon.reach = number(melee.reach, `${id}/reach`)
    }
    if (match[1] === 'bow') Object.assign(weapon, { damage: number(args.damage, `${id}/damage`), ammo: 'Arrow',
      drawTime: number(constantValue(readFileSync(join(directory, 'Ranged.kt'), 'utf8'), 'BOW_DRAW_MILLIS'), 'bow draw') / 1000 })
    const thrown = source.match(/rangedHit\(\s*it,\s*damage = ([\d.]+)F/)
    if (thrown) weapon.thrownDamage = Number(thrown[1])
    return [weapon]
  })
}

// A box of the vanilla player model, unwrapped the way equipment textures are (64x32 units).
// Feet are at y=0 and the player faces +z, so its right-hand side is -x.
function box([x, y, z], [w, h, d], [u, v], inflate, mirror) {
  const [X, Y, Z] = [x + w + inflate, y + h + inflate, z + d + inflate]
  ;[x, y, z] = [x - inflate, y - inflate, z - inflate]
  const faces = [
    [[[x,Y,Z], [x,y,Z], [X,y,Z], [X,Y,Z]], u + d, v + d, w, h],
    [[[X,Y,z], [X,y,z], [x,y,z], [x,Y,z]], u + 2 * d + w, v + d, w, h],
    [[[x,Y,z], [x,y,z], [x,y,Z], [x,Y,Z]], mirror ? u + d + w : u, v + d, d, h],
    [[[X,Y,Z], [X,y,Z], [X,y,z], [X,Y,z]], mirror ? u : u + d + w, v + d, d, h],
    [[[x,Y,z], [x,Y,Z], [X,Y,Z], [X,Y,z]], u + d, v, w, d],
    [[[x,y,Z], [x,y,z], [X,y,z], [X,y,Z]], u + d + w, v, w, d],
  ]
  const positions = [], uvs = []
  for (const [corners, left, top, width, height] of faces) {
    const [a, b] = mirror ? [left + width, left] : [left, left + width]
    const uv = [[a, top], [a, top + height], [b, top + height], [b, top]]
    for (const i of [0,1,2,0,2,3]) {
      positions.push(...corners[i])
      uvs.push(uv[i][0] / 64, 1 - uv[i][1] / 32)
    }
  }
  return { positions, uvs }
}

// Turn the player's front towards the preview camera, which looks down the x axis.
const faceCamera = mesh => ({ ...mesh, positions: mesh.positions.map((n, i, all) =>
  i % 3 === 0 ? all[i + 2] : i % 3 === 2 ? -all[i - 2] : n) })

// One entry per armor set, drawn as worn: equipment textures on the body, the item model on the head.
function exportArmor(iteration, iterationId, pack, output) {
  const file = join(iteration, 'src/main/kotlin/net/aechronis/server/constants/Armor.kt')
  if (!existsSync(file)) return []
  const source = stripComments(readFileSync(file, 'utf8'))
  const pieces = [...source.matchAll(/(?<!fun )\bpiece\s*\(/g)].map(match => {
    const body = callArguments(source, match.index + match[0].length - 1)
    const [id, name] = splitArguments(body).slice(0, 2).map(value => string(value, 'armor name'))
    return { id, name, args: namedArguments(body) }
  })
  return [...new Set(pieces.map(piece => piece.id.split('-')[0]))].map(set => {
    const own = pieces.filter(piece => piece.id.startsWith(`${set}-`))
    const total = field => Number(own.reduce((sum, { id, args }) =>
      sum + (args[field] ? number(args[field], `${id}/${field}`) : 0), 0).toFixed(3))
    const lore = source.match(new RegExp(`\\bval\\s+${set}Lore\\s*=\\s*listOf\\s*\\(`))
    const layer = (folder, boxes) => {
      const texture = `${set}-${folder}.png`
      copyFileSync(join(pack, `textures/entity/equipment/${folder}/${set}.png`), join(output, texture))
      const parts = boxes.map(args => box(...args))
      return { texture, positions: parts.flatMap(p => p.positions), uvs: parts.flatMap(p => p.uvs) }
    }
    const legs = inflate => [[[-3.9, 0, -2], [4, 12, 4], [0, 16], inflate], [[-0.1, 0, -2], [4, 12, 4], [0, 16], inflate, true]]
    const body = inflate => [[-4, 12, -2], [8, 12, 4], [16, 16], inflate]
    // The head slot draws the item at 10/16 scale, centred on the head.
    const head = exportItemModel(pack, `${set}-helmet`, output).map(mesh => ({ ...mesh,
      positions: mesh.positions.map((n, i) => (n - 8) * 0.625 + (i % 3 === 1 ? 28 : 0)) }))
    const meshes = [
      layer('humanoid_leggings', [body(0.5), ...legs(0.5)]),
      layer('humanoid', [body(1), [[-8, 12, -2], [4, 12, 4], [40, 16], 1], [[4, 12, -2], [4, 12, 4], [40, 16], 1, true], ...legs(1)]),
      ...head,
    ].map(faceCamera)
    rmSync(join(output, `${set}-helmet.json`)) // already merged into the set
    writeFileSync(join(output, `${set}.json`), compact({ meshes }))
    return {
      id: set,
      name: `${set[0].toUpperCase()}${set.slice(1)} Armor`,
      armor: total('points'),
      pieces: own.map(({ name, args }) => ({ name, armor: number(args.points, name) })),
      speed: Math.round(total('speed') * 100),
      knockbackResistance: Math.round(total('knockbackResistance') * 100),
      abilities: lore ? [...callArguments(source, lore.index + lore[0].length - 1).matchAll(/line\("\[([^\]"$]+)\]"/g)].map(m => m[1]) : [],
      model: `/iterations/${iterationId}/weapons/${set}.json`,
    }
  })
}

const site = fileURLToPath(new URL('../', import.meta.url))
const iterations = join(site, '../modules/iterations')
const catalogues = {}
for (const entry of readdirSync(iterations, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
  if (!entry.isDirectory() || entry.name.startsWith('.')) continue
  const iterationId = entry.name
  const iteration = join(iterations, iterationId)
  const constants = readConstants(iteration, ['Gun', 'Melee', 'Ammo'])
  const guns = constants.filter(({ type, owner }) => type === 'Gun' && owner === 'Guns')
  const melees = constants.filter(({ type }) => type === 'Melee')
  const medieval = readWeaponFiles(iteration)
  if (!guns.length && !melees.length && !medieval.length) continue
  const ammoNames = ammunitionNames(constants)
  const gunDefinitions = new Map(guns.map(definition => [string(definition.args.name, 'gun name'), definition]))
  const output = join(site, 'src/public/iterations', iterationId, 'weapons')
  // This directory contains only generated exports. Remove obsolete weapon assets too.
  rmSync(output, { recursive: true, force: true })
  mkdirSync(output, { recursive: true })
  const weapons = []
  const models = join(iteration, 'models')
  for (const file of (existsSync(models) ? readdirSync(models, { withFileTypes: true }) : [])
    .filter(entry => entry.isFile() && entry.name.endsWith('.bbmodel')).map(entry => entry.name).sort()) {
    const id = file.slice(0, -8)
    const definition = gunDefinitions.get(id)
    if (!definition) throw new Error(`No gun definition for ${file}`)
    const args = { ...defaultsFor('Gun', definition.source, iteration), ...definition.args }
    const stat = field => number(args[field], `${iterationId}/${id}/${field}`)
    const ammo = ammoNames.get(args.ammo)
    if (!ammo) throw new Error(`Unknown ammunition for ${iterationId}/${id}: ${args.ammo}`)
    const model = JSON.parse(readFileSync(join(iteration, 'models', file), 'utf8'))
    const textures = model.textures.map((texture, index) => {
      const filename = `${id}-${index}.png`
      writeFileSync(join(output, filename), Buffer.from(texture.source.split(',')[1], 'base64'))
      return { ...texture, filename }
    })
    // Current authored meshes are already in model space. Fail if this changes.
    for (const node of [...model.groups, ...model.elements.filter(e => e.type === 'mesh')]) {
      if (node.rotation?.some(n => n !== 0)) throw new Error(`Unsupported static rotation in ${file}: ${node.name}`)
    }
    const meshes = textures.map(texture => {
      const positions = [], uvs = []
      for (const element of model.elements.filter(e => e.type === 'mesh' && e.visibility !== false)) {
        for (const face of Object.values(element.faces)) {
          if (face.texture !== texture.uuid) continue
          if (![3, 4].includes(face.vertices.length)) throw new Error(`Unsupported polygon in ${file}`)
          const vertices = face.vertices
          const triangles = vertices.length === 3 ? [0, 1, 2] : [0, 1, 2, 0, 2, 3]
          for (const index of triangles) {
            const key = vertices[index]
            positions.push(...element.vertices[key].map(n => Number(n.toFixed(6))))
            const [u, v] = face.uv[key]
            uvs.push(u / texture.uv_width, 1 - v / texture.uv_height)
          }
        }
      }
      if (!positions.length) throw new Error(`Empty texture geometry in ${file}`)
      return { texture: texture.filename, positions, uvs }
    })
    writeFileSync(join(output, `${id}.json`), compact({ meshes }))
    weapons.push({ id, name: displayName(args.itemName), ammo,
      magazine: stat('maxAmmo'), damage: stat('damage'),
      mode: boolean(args.automatic, `${id}/automatic`) ? 'Automatic' : 'Single shot',
      reload: stat('reloadTime') / 1000,
      rpm: Math.round(60_000 / stat('cooldown')),
      recoilMin: stat('recoilMin'), recoilMax: stat('recoilMax'),
      spreadMin: stat('spreadMin'), spreadMax: stat('spreadMax'),
      maxRange: stat('maxRange'),
    })
  }
  const pack = join(iteration, 'resource-pack/assets/aechronis')
  for (const definition of melees) {
    const args = { ...defaultsFor('Melee', definition.source, iteration), ...definition.args }
    const id = string(args.name, 'melee name')
    const name = displayName(args.itemName)
    if (weapons.some(weapon => weapon.id === id)) throw new Error(`Duplicate weapon ID: ${iterationId}/${id}`)
    const stat = field => number(args[field], `${iterationId}/${id}/${field}`)
    exportItemModel(pack, id, output)
    weapons.push({ id, name, damage: stat('damage'), attackSpeed: stat('attackSpeed'), knockback: stat('knockback') })
  }
  for (const weapon of medieval) {
    exportItemModel(pack, weapon.id === 'iron-spear' ? 'spear' : weapon.id, output, weapon.id)
    weapons.push(weapon)
  }
  catalogues[iterationId] = weapons.map(weapon => ({
    ...weapon, model: `/iterations/${iterationId}/weapons/${weapon.id}.json`,
  }))
  const page = `<!-- Generated by scripts/sync-weapons.mjs; edit the generator to update this page. -->
<script setup>
import WeaponCatalogue from '../../../.vitepress/theme/WeaponCatalogue.vue'
</script>

# Weapons

<WeaponCatalogue iteration="${iterationId}" />

`
  const pages = join(site, 'src/iterations', iterationId)
  mkdirSync(pages, { recursive: true })
  writeFileSync(join(pages, 'weapons.md'), page)
  const armor = exportArmor(iteration, iterationId, pack, output)
  if (armor.length) {
    catalogues[`${iterationId}/armor`] = armor
    writeFileSync(join(pages, 'armor.md'), page.replace('# Weapons', '# Armor').replace(`"${iterationId}"`, `"${iterationId}/armor"`))
  }
  console.log(`Exported ${weapons.length} weapon models and their current stats for ${iterationId}.`)
}
writeFileSync(join(site, '.vitepress/theme/weapons.json'), JSON.stringify(catalogues, null, 2) + '\n')

// Answers the stats API from a frozen stats.json (the server's stats/stats.json at the end of an iteration),
// so a past iteration's stats page works without the game server. Mirrors Stats.query / history / search in
// modules/stats; keep the two in step.

const SORT_KEYS = ['kills', 'deaths', 'kd', 'capsBroken', 'capsCompleted', 'playtime']
const NATION_SORT_KEYS = ['kills', 'deaths', 'kd', 'playtime']

// The server leaves zero counts out of the file.
function value(p, key) {
  const kills = p.kills ?? 0
  const deaths = p.deaths ?? 0
  return key === 'kd' ? (deaths === 0 ? kills : kills / deaths) : (p[key] ?? 0)
}

// Kotlin's String.compareTo order (UTF-16 code units), not locale collation, so ties sort like the server.
const byName = (a, b) => { const x = a.name.toLowerCase(), y = b.name.toLowerCase(); return x < y ? -1 : x > y ? 1 : 0 }

const bucketOf = (bucket, type) => Object.values((type === 'town' ? bucket.towns : type === 'nation' ? bucket.nations : bucket.players) ?? {})

function row(p, type, keys) {
  const out = { name: p.name }
  if (type !== 'nation') out.nation = p.nation ?? null
  if (type === 'player') out.town = p.town ?? null
  for (const k of keys) out[k] = k === 'kd' ? Number(value(p, k).toFixed(2)) : value(p, k)
  return out
}

function query(data, params) {
  const type = ['town', 'nation'].includes(params.type) ? params.type : 'player'
  const war = params.scope === 'war'
  const keys = (type === 'player' ? SORT_KEYS : NATION_SORT_KEYS).filter(k => !war || k !== 'playtime')
  const sort = params.sort ?? 'kills'
  if (!keys.includes(sort)) throw new Error(`Unknown sort '${sort}'`)
  const weeks = Object.keys(data.war ?? {}).sort().reverse()
  const week = war ? (params.week ?? weeks[0] ?? null) : null
  const bucket = war ? data.war?.[week] : data
  const snapshot = bucket ? bucketOf(bucket, type).filter(p => p.name) : []
  const top = [...snapshot].sort((a, b) => value(b, sort) - value(a, sort) || byName(a, b))
  // Ties share a rank, matching the per-player rank below.
  let rank = 0
  const players = top.slice(0, 20).map((p, i) => {
    if (i === 0 || value(p, sort) !== value(top[i - 1], sort)) rank = i + 1
    return { ...row(p, type, keys), rank }
  })
  const name = params.player?.toLowerCase()
  const me = name && snapshot.find(p => p.name.toLowerCase() === name)
  const player = me
    ? { ...row(me, type, keys), ranks: Object.fromEntries(keys.map(k => [k, 1 + snapshot.filter(p => value(p, k) > value(me, k)).length])) }
    : null
  return { sort, total: snapshot.length, ...(war ? { week, weeks, rally: bucket?.rally ?? [] } : {}), players, player }
}

function history(data, params) {
  const type = ['town', 'nation'].includes(params.type) ? params.type : 'player'
  const name = (params.player ?? '').toLowerCase()
  const group = type === 'town' ? 'towns' : type === 'nation' ? 'nations' : 'players'
  const keys = Object.entries(data[group] ?? {}).filter(([, p]) => p.name.toLowerCase() === name).map(([k]) => k)
  const rows = Object.keys(data.war ?? {}).sort().reverse()
    .map(week => [week, keys.map(k => data.war[week][group]?.[k]).find(Boolean)])
    .filter(([, p]) => p)
    .slice(0, 12)
  return {
    name: rows[0]?.[1].name ?? name,
    type,
    weeks: rows.map(([week, p]) => ({
      week,
      kills: value(p, 'kills'),
      deaths: value(p, 'deaths'),
      kd: Number(value(p, 'kd').toFixed(2)),
      capsBroken: value(p, 'capsBroken'),
      capsCompleted: value(p, 'capsCompleted'),
    })),
  }
}

function search(data, params) {
  const q = (params.q ?? '').trim().toLowerCase()
  const all = [
    ...bucketOf(data, 'player').map(p => ({ name: p.name, type: 'player', nation: p.nation })),
    ...bucketOf(data, 'town').map(p => ({ name: p.name, type: 'town', nation: p.nation })),
    ...bucketOf(data, 'nation').map(p => ({ name: p.name, type: 'nation' })),
  ].filter(e => e.name && e.name.toLowerCase().includes(q))
  const seen = new Set()
  const starts = e => e.name.toLowerCase().startsWith(q)
  const results = all
    .filter(e => !seen.has(`${e.type}:${e.name.toLowerCase()}`) && seen.add(`${e.type}:${e.name.toLowerCase()}`))
    .sort((a, b) => starts(b) - starts(a) || byName(a, b))
    .slice(0, 8)
    .map(e => (e.nation ? e : { name: e.name, type: e.type }))
  return { results }
}

const loaded = new Map()

/** Loads the frozen stats file at [url] once and answers one API call: path '' (/stats), '/search' or '/history'. */
export async function archiveRequest(url, params, path) {
  if (!loaded.has(url)) {
    loaded.set(url, fetch(url).then(r => {
      if (!r.ok) throw new Error()
      return r.json()
    }))
  }
  let data
  try {
    data = await loaded.get(url)
  } catch (e) {
    loaded.delete(url) // let a later call retry
    throw e
  }
  return path === '/search' ? search(data, params) : path === '/history' ? history(data, params) : query(data, params)
}

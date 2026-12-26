// Development stand-in for the planner's server. It is a Vite plugin that only
// runs in `vite` (serve), so nothing here reaches the production build.
// Open planner.html#<scenario>; plans live in memory until Vite restarts.
import { readFileSync } from 'node:fs';
import { Plan, planProblems } from '../js/planner-plan.mjs';

const SCENARIOS = {
  small: 'Greece, 15 nodes, nothing planned yet',
  largest: 'China, 3,252 nodes, nothing planned yet',
  'nation-<name>': 'any nation in towns.json, with its starting towns',
  share: 'Greece with a town at exactly 20% (3 of 15) and one a node below',
  failsave: 'the first two saves fail, later ones work',
  refusesave: 'every save is refused with a 400',
  expired: 'the link has expired',
  expiring: 'the link expires at the first save',
  reject: 'the page finds no problem, but submitting is refused',
  readonly: 'staff view with changes since the approved plan',
  names: 'only leaders and helpers can change',
  html: 'names that contain HTML',
};

export function plannerMock() {
  const read = name => JSON.parse(readFileSync(new URL(`../nodes/${name}.json`, import.meta.url)));
  let files;
  const load = () => files ||= { territories: read('world').territories, ...read('towns') };
  const links = new Map();

  function nodesOf(nation) {
    const { nations, towns } = load();
    return [...new Set(nations[nation].towns.flatMap(name => towns[name]?.territories || []))];
  }
  function split(nodes, sizes) {
    let from = 0;
    return sizes.map(([name, size], i) => {
      const part = nodes.slice(from, from += size);
      return { name, home: part[0], nodes: part, leader: `Leader_${i + 1}`, helper: i ? null : 'Helper_1', capital: i === 0 };
    });
  }

  function open(token) {
    const { nations, towns } = load();
    const link = { nation: 'Greece', mode: 'edit', towns: [], approvedTowns: null, saves: 0 };
    const greece = nodesOf('Greece');
    if (token === 'largest') link.nation = 'China';
    else if (token.startsWith('nation-')) {
      link.nation = token.slice(7);
      if (!Object.hasOwn(nations, link.nation)) return null;
      link.towns = nations[link.nation].towns.map(name => ({ name, home: towns[name].home, nodes: towns[name].territories,
        leader: null, helper: null, capital: name === nations[link.nation].capital }));
    } else if (token === 'share') link.towns = split(greece, [['Athens', 10], ['Exactly', 3], ['Below', 2]]);
    else if (token === 'reject' || token === 'names') link.towns = split(greece, [['Athens', 9], ['Sparta', 6]]);
    else if (token === 'readonly') {
      link.approvedTowns = split(greece, [['Athens', 9], ['Sparta', 6]]);
      link.towns = split(greece, [['Athens', 7], ['Lakonia', 8]]);
      link.towns[1].home = link.approvedTowns[1].home;
    } else if (token === 'html') {
      link.towns = split(greece, [['<img src=x onerror=alert(1)>', 9], ['<b>Bold</b>', 6]]);
      link.towns[0].leader = '"><script>';
    } else if (!Object.hasOwn(SCENARIOS, token)) return null;
    if (['readonly', 'names'].includes(token)) link.mode = token;
    return link;
  }

  function check(link) {
    const { nations, territories } = load();
    link.otherNodes ||= new Set(Object.keys(nations).filter(name => name !== link.nation).flatMap(nodesOf));
    const plan = new Plan(nodesOf(link.nation), link.towns);
    const problems = planProblems(plan, { mode: link.mode, otherNodes: link.otherNodes,
      neighborsOf: id => territories[id]?.neighbors || [] });
    // Two checks that only a server can make.
    for (const town of plan.towns) {
      if (/^taken$/i.test(town.name.trim())) {
        problems.push({ code: 'town-taken', level: 'block', town: town.name.trim(), message: 'Another nation already uses this name.' });
      }
      for (const name of [town.leader, town.helper]) if (/^nobody$/i.test(name.trim())) {
        problems.push({ code: 'player-unknown', level: 'block', town: town.name.trim() || null, message: `No Minecraft account is named ${name}.` });
      }
    }
    return problems;
  }

  function answer(token, action, body) {
    if (token === 'expired') return [410, { error: 'expired' }];
    if (!links.has(token)) links.set(token, open(token));
    const link = links.get(token);
    if (!link) return [404, { error: `Unknown link. This mock knows: ${Object.keys(SCENARIOS).join(', ')}.` }];
    if (action === 'state' && !body) {
      const problems = check(link);
      return [200, { nation: link.nation, mode: link.mode, expires: new Date(Date.now() + 86_400_000).toISOString(),
        worldUrl: 'nodes/world.json', nodes: nodesOf(link.nation),
        otherNations: Object.entries(load().nations).filter(([name]) => name !== link.nation)
          .map(([name, { color }]) => ({ name, color, nodes: nodesOf(name) })),
        towns: link.towns, approvedTowns: link.approvedTowns, problems }];
    }
    if (!body || !Array.isArray(body.towns) || !['save', 'submit'].includes(action)) return [400, { error: 'Bad request.' }];
    if (link.mode === 'readonly') return [403, { error: 'This link is read-only.' }];
    if (token === 'expiring') return [410, { error: 'expired' }];
    if (token === 'refusesave') return [400, { error: 'The plan was refused.' }];
    if (action === 'save' && token === 'failsave' && link.saves++ < 2) return [500, { error: 'The save failed on purpose.' }];
    link.towns = body.towns;
    const problems = check(link);
    if (action === 'save') return [200, { problems }];
    if (token === 'reject') {
      problems.push({ code: 'player-unknown', level: 'block', town: null, message: 'The server refuses this plan on purpose.' });
    }
    return [200, problems.some(problem => problem.level === 'block') ? { submitted: false, problems } : { submitted: true }];
  }

  return {
    name: 'planner-mock',
    apply: 'serve',
    configureServer(server) {
      server.middlewares.use('/paste/plan/', async (request, response) => {
        let status = 400, result = { error: 'Bad request.' };
        try {
          const [token, action] = request.url.split('?')[0].split('/').filter(Boolean).map(decodeURIComponent);
          let body = null;
          if (request.method === 'POST') {
            const parts = [];
            for await (const part of request) parts.push(part);
            body = JSON.parse(Buffer.concat(parts).toString());
          }
          [status, result] = answer(token, action, body);
        } catch (error) { console.error('Planner mock:', error); }
        response.writeHead(status, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify(result));
      });
    },
  };
}

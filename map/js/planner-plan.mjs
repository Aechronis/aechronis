// The town plan and the page's own checks, without any page or map code.
// The server checks every plan again; its answer always wins.

// Rule 6.5(c), in whole nodes. A rounded percentage would accept 19.96%.
export const meetsShare = (townNodes, nationNodes) => townNodes * 5 >= nationNodes;
export const nodesNeeded = (townNodes, nationNodes) =>
  Math.max(0, Math.ceil(nationNodes / 5) - townNodes);
// Rounds down, so a town below 20% never shows as 20.0%.
export const sharePercent = (townNodes, nationNodes) =>
  `${(nationNodes ? Math.floor(townNodes * 1000 / nationNodes) / 10 : 0).toFixed(1)}%`;

const text = value => (typeof value === 'string' ? value : '');
const fold = value => value.trim().toLowerCase();

export class Plan {
  constructor(nodes, towns = []) {
    this.nodes = new Set(nodes.map(Number));
    this.owner = new Map();  // node id → town
    this.towns = [];
    this.nextKey = 1;
    for (const source of towns) {
      const town = this.addTown(text(source.name));
      town.leader = text(source.leader);
      town.helper = text(source.helper);
      town.capital = source.capital === true;
      for (const id of source.nodes || []) if (!this.owner.has(Number(id))) this.assign(Number(id), town);
      if (source.home != null && this.townOf(Number(source.home)) === town) town.home = Number(source.home);
    }
  }

  addTown(name = '') {
    const used = new Set(this.towns.map(town => town.color));
    let color = 0;
    while (used.has(color)) color++;
    const town = { key: this.nextKey++, name, home: null, leader: '', helper: '', capital: false, count: 0, color };
    this.towns.push(town);
    return town;
  }

  removeTown(town) {
    const freed = this.nodesOf(town);
    for (const id of freed) this.assign(id, null);
    this.towns.splice(this.towns.indexOf(town), 1);
    return freed;
  }

  townOf(id) { return this.owner.get(id) || null; }
  nodesOf(town) { return [...this.owner].filter(([, owner]) => owner === town).map(([id]) => id); }
  unassigned() { return [...this.nodes].filter(id => !this.owner.has(id)); }
  get unassignedCount() { return this.nodes.size - this.owner.size; }

  // Moves a node to one town, or to none. Returns whether anything changed.
  assign(id, town) {
    const previous = this.townOf(id);
    if (!this.nodes.has(id) || previous === town) return false;
    if (previous) {
      previous.count--;
      if (previous.home === id) previous.home = null;
    }
    if (town) { this.owner.set(id, town); town.count++; } else this.owner.delete(id);
    return true;
  }

  setHome(town, id) {
    if (!this.nodes.has(id) || town.home === id) return false;
    this.assign(id, town);
    town.home = id;
    return true;
  }

  setCapital(town) { for (const other of this.towns) other.capital = other === town; }

  snapshot() {
    return { owner: new Map(this.owner), towns: this.towns.map(town => ({ town, values: { ...town } })) };
  }

  // Names typed since the snapshot stay; undoing a drag must not undo typing.
  restore({ owner, towns }) {
    const present = new Set(this.towns);
    this.towns = towns.map(({ town, values }) => {
      const { name, leader, helper } = present.has(town) ? town : values;
      return Object.assign(town, values, { name, leader, helper });
    });
    this.owner = new Map(owner);
  }

  toJSON() {
    const nodes = new Map(this.towns.map(town => [town, []]));
    for (const [id, town] of this.owner) nodes.get(town).push(id);
    return this.towns.map(town => ({
      name: town.name.trim(), home: town.home, nodes: nodes.get(town).sort((a, b) => a - b),
      leader: town.leader.trim() || null, helper: town.helper.trim() || null, capital: town.capital,
    }));
  }
}

export function groupCount(ids, neighborsOf) {
  const left = new Set(ids);
  let groups = 0;
  for (const start of left) {
    groups++;
    left.delete(start);
    const queue = [start];
    while (queue.length) {
      for (const next of neighborsOf(queue.pop())) if (left.delete(next)) queue.push(next);
    }
  }
  return groups;
}

// Codes of the checks below. While a change is not saved yet, the page shows
// its own result for these and keeps the server's last result for all others.
export const LOCAL_CODES = new Set(['unassigned', 'name', 'home', 'leader', 'capital', 'share',
  'town-duplicate', 'player-duplicate', 'connected', 'border']);

function duplicates(entries) {
  const seen = new Map();
  for (const [value, town] of entries) {
    if (!fold(value)) continue;
    if (!seen.has(fold(value))) seen.set(fold(value), { value: value.trim(), towns: [] });
    seen.get(fold(value)).towns.push(town);
  }
  return [...seen.values()].filter(({ towns }) => towns.length > 1);
}

export function planProblems(plan, { mode = 'edit', otherNodes = new Set(), neighborsOf = () => [] } = {}) {
  const problems = [];
  const add = (code, town, message, level = 'block') =>
    problems.push({ code, level, town: town ? town.name.trim() || null : null, message });
  const total = plan.nodes.size;
  // Once the towns exist in-game, only leaders and helpers can still be fixed.
  if (mode !== 'names') {
    const left = plan.unassignedCount;
    if (left) add('unassigned', null, `${left} ${left === 1 ? 'node is' : 'nodes are'} not in a town yet.`);
    const capitals = plan.towns.filter(town => town.capital).length;
    if (capitals !== 1) add('capital', null, capitals ? 'Only one town can be the capital.' : 'Choose a capital.');
    for (const { value } of duplicates(plan.towns.map(town => [town.name, town]))) {
      add('town-duplicate', null, `Two towns are named ${value}.`);
    }
  }
  const groups = new Map(plan.towns.map(town => [town, []]));
  if (mode !== 'names') for (const [id, town] of plan.owner) groups.get(town).push(id);
  plan.towns.forEach((town, i) => {
    const which = town.name.trim() ? '' : `Town ${i + 1}: `;
    if (mode !== 'names') {
      if (!town.name.trim()) add('name', town, `${which}Enter a name.`);
      if (town.home === null) add('home', town, `${which}Choose a home node.`);
      if (!meetsShare(town.count, total)) {
        const needed = nodesNeeded(town.count, total);
        add('share', town, `${which}Needs ${needed} more ${needed === 1 ? 'node' : 'nodes'} to reach 20%.`);
      }
      const separate = groupCount(groups.get(town), neighborsOf);
      if (separate > 1) add('connected', town, `${which}The nodes are in ${separate} separate groups.`, 'warn');
      if (town.home !== null && neighborsOf(town.home).some(id => otherNodes.has(id))) {
        add('border', town, `${which}The home node touches another nation’s nodes.`, 'warn');
      }
    }
    if (!town.leader.trim()) add('leader', town, `${which}Enter the leader’s Minecraft name.`);
  });
  for (const { value } of duplicates(plan.towns.flatMap(town => [[town.leader, town], [town.helper, town]]))) {
    add('player-duplicate', null, `${value} is listed more than once.`);
  }
  return problems;
}

// What staff need to see: every node whose town changed, and a line per change.
export function planChanges(plan, approvedTowns) {
  const approved = new Plan([...plan.nodes], approvedTowns);
  const removedNodes = approvedTowns.flatMap(town => town.nodes || []).filter(id => !plan.nodes.has(Number(id))).length;
  const matches = new Map();  // town → its approved version
  const free = new Set(approved.towns);
  const match = (town, old) => { if (old) { matches.set(town, old); free.delete(old); } };
  for (const town of plan.towns) match(town, [...free].find(old => fold(old.name) === fold(town.name)));
  // A renamed town keeps its home node.
  for (const town of plan.towns) {
    if (!matches.has(town) && town.home !== null) match(town, [...free].find(old => old.home === town.home));
  }
  const nodes = [...plan.nodes].filter(id => {
    const now = plan.townOf(id), before = approved.townOf(id);
    return now ? matches.get(now) !== before || !before : before !== null;
  });
  const lines = [];
  const label = town => town.name.trim() || 'Unnamed town';
  for (const town of plan.towns) {
    const old = matches.get(town);
    if (!old) { lines.push(`${label(town)}: new town with ${town.count} nodes`); continue; }
    if (old.name.trim() !== town.name.trim()) lines.push(`${label(town)}: renamed from ${label(old)}`);
    const added = plan.nodesOf(town).filter(id => approved.townOf(id) !== old).length;
    const removed = approved.nodesOf(old).filter(id => plan.townOf(id) !== town).length;
    if (added || removed) lines.push(`${label(town)}: ${added} nodes added, ${removed} removed`);
    if (old.home !== town.home) lines.push(`${label(town)}: home node ${old.home ?? 'none'} is now ${town.home ?? 'none'}`);
    if (old.capital !== town.capital) lines.push(`${label(town)}: ${town.capital ? 'now' : 'no longer'} the capital`);
    for (const role of ['leader', 'helper']) {
      if (fold(old[role]) !== fold(town[role])) {
        lines.push(`${label(town)}: ${role} ${old[role].trim() || 'none'} is now ${town[role].trim() || 'none'}`);
      }
    }
  }
  for (const old of free) lines.push(`${label(old)}: removed, it had ${old.count} nodes`);
  if (removedNodes) lines.push(`${removedNodes} approved nodes no longer belong to the nation`);
  return { nodes, lines };
}

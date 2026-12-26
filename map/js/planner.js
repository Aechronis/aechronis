import earthOverviewUrl from '../assets/earth-overview.jpg';
import { Plan, LOCAL_CODES, planProblems, planChanges, sharePercent, meetsShare, nodesNeeded } from './planner-plan.mjs';
import { Autosaver } from './planner-save.mjs';
import { createPlannerMap } from './planner-map.mjs';
import { loadMapFonts, TOOLTIP_STYLE } from './map-layers.mjs';
import { setupPanelTabs } from './panel-tabs.mjs';
import { resourceDetails, territoryResourceKeys } from './territory-resources.mjs';
import { MAP_BOUNDS, WORLD_WIDTH } from './map-config.mjs';
import { wrapX } from './world-wrap.mjs';

// Names come from players and the server. Everything here is set as text or
// as an input's value, never as HTML.
const $ = id => document.getElementById(id);
const el = (tag, props = {}, ...children) => {
  const element = Object.assign(document.createElement(tag), props);
  element.append(...children);
  return element;
};

const FREE_COLOR = [240, 235, 215];
// Distinct with the common kinds of colour blindness; names are on the map too.
const TOWN_COLORS = [[230, 159, 0], [86, 180, 233], [0, 158, 115], [204, 121, 167], [213, 94, 0],
  [0, 114, 178], [240, 228, 66], [148, 103, 189], [140, 86, 75], [127, 200, 80]];
const townColor = town => TOWN_COLORS[town.color % TOWN_COLORS.length];

// --- Server --------------------------------------------------------------
const token = (() => {
  try { return decodeURIComponent(location.hash.slice(1)); } catch { return ''; }
})();
window.addEventListener('hashchange', () => location.reload());

async function request(action, body) {
  let response;
  try {
    response = await fetch(`/paste/plan/${encodeURIComponent(token)}/${action}`, {
      method: body ? 'POST' : 'GET', cache: 'no-store', credentials: 'omit',
      signal: AbortSignal.timeout(30_000),
      ...(body && { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
    });
  } catch { throw new Error('The server can’t be reached.'); }
  const answer = await response.json().catch(() => null);
  if (!response.ok) {
    throw Object.assign(new Error(typeof answer?.error === 'string' ? answer.error
      : `The server had a problem (HTTP ${response.status}).`), { status: response.status });
  }
  if (!answer || typeof answer !== 'object') throw new Error('The server sent an answer this page can’t read.');
  return answer;
}

// --- Loading -------------------------------------------------------------
const EXPIRED = 'This link has expired. Press “Open town planner” in your nation’s ticket to get a new one.';

function stopLoading(message, retry = false) {
  $('loading-text').textContent = message;
  $('loading-progress').hidden = true;
  $('loading-retry').hidden = !retry;
}
$('loading-retry').addEventListener('click', () => location.reload());

function loadWorld(url, nations) {
  const worker = new Worker(new URL('./planner-worker.mjs', import.meta.url), { type: 'module' });
  const bar = $('loading-progress');
  bar.hidden = false;
  return new Promise((resolve, reject) => {
    worker.onerror = event => reject(new Error(event.message || 'The map could not be prepared.'));
    worker.onmessage = ({ data }) => {
      if (data.progress) {
        const { loaded, total } = data.progress;
        const megabytes = bytes => (bytes / 1e6).toFixed(1);
        $('loading-text').textContent = total ? `Loading the map: ${megabytes(loaded)} of ${megabytes(total)} MB`
          : `Loading the map: ${megabytes(loaded)} MB`;
        if (total) { bar.max = total; bar.value = loaded; } else bar.removeAttribute('value');
      } else if (data.preparing) {
        $('loading-text').textContent = 'Preparing the map…';
        bar.removeAttribute('value');
      } else if (data.error) reject(new Error(data.error));
      else resolve(data.result);
    };
    worker.postMessage({ url: new URL(url, document.baseURI).href, nations });
  }).finally(() => worker.terminate());
}

// A nation without a usable colour stays grey, as on the world map.
function readNations(nations) {
  return (Array.isArray(nations) ? nations : []).map(({ name, color, nodes }) => ({
    name: String(name ?? ''), nodes: Array.isArray(nodes) ? nodes.map(Number) : [],
    color: Array.isArray(color) && color.length === 3 && color.every(Number.isFinite) ? color : [0, 0, 0],
  }));
}

function finishLoading() {
  const loading = $('loading');
  loading.classList.add('is-hidden');
  loading.addEventListener('transitionend', () => loading.remove(), { once: true });
}

async function start() {
  if (!token) return stopLoading('This page needs a private link. Press “Open town planner” in your nation’s ticket.');
  try {
    const state = await request('state');
    if (!Array.isArray(state.nodes) || !Array.isArray(state.towns) || typeof state.worldUrl !== 'string') {
      throw new Error('The server sent a plan this page can’t read.');
    }
    if (!state.nodes.length) return stopLoading('This nation has no nodes. Tell staff in your ticket.');
    const overview = new Image();
    overview.src = earthOverviewUrl;
    const otherNations = readNations(state.otherNations);
    const nations = [{ name: String(state.nation ?? ''), color: [120, 120, 120], nodes: state.nodes.map(Number) }, ...otherNations];
    const [world] = await Promise.all([loadWorld(state.worldUrl, nations), overview.decode(), loadMapFonts()]);
    openPlanner(state, otherNations, world, overview);
  } catch (error) {
    if (error.status === 410) stopLoading(EXPIRED);
    else stopLoading(error.message, true);
    console.error('Town planner:', error);
  }
}

// --- Planner -------------------------------------------------------------
function openPlanner(state, otherNations, world, overview) {
  const mode = ['edit', 'names'].includes(state.mode) ? state.mode : 'readonly';
  const spaced = name => name.replace(/_/g, ' ');
  const nationName = spaced(String(state.nation ?? ''));
  const otherNodes = new Map(otherNations.flatMap(({ name, nodes }) => nodes.map(id => [id, spaced(name)])));
  const neighbors = new Map();
  const neighborsOf = id => {
    if (!neighbors.has(id)) neighbors.set(id, (world.territories[id]?.neighbors || []).map(Number));
    return neighbors.get(id);
  };
  let plan = new Plan(state.nodes, state.towns);
  let active = plan.towns[0] || null;
  let serverProblems = Array.isArray(state.problems) ? state.problems : [];
  let submitting = false;
  let tool = 'move';
  let cursor = null;
  const undoStack = [];
  const total = plan.nodes.size;
  const openTab = setupPanelTabs($('panels'));

  document.body.dataset.mode = mode;
  document.title = `${nationName} · Town planner`;
  $('nation-title').textContent = nationName;
  $('mode-text').textContent = {
    edit: 'Divide all nodes into towns, then submit the plan.',
    names: 'The towns exist in-game. Only leaders and helpers can change.',
    readonly: 'Read-only view of this plan.',
  }[mode];
  const expires = new Date(state.expires);
  if (!Number.isNaN(expires.getTime())) {
    $('expires').textContent = `This link works until ${expires.toLocaleString([], { dateStyle: 'medium', timeStyle: 'short' })}.`;
  }

  const locked = () => mode === 'readonly' || submitting || saver.state === 'expired';
  const canEditTowns = () => mode === 'edit' && !locked();

  // --- Saving ---
  // A copy stays in this browser until the server has the plan, so a failed
  // save or an expired link does not lose work.
  const draftKey = `aechronis-town-plan:${state.nation}`;
  let draftKept = false;
  function keepDraft() {
    try {
      localStorage.setItem(draftKey, JSON.stringify({ at: Date.now(), worldUrl: state.worldUrl, towns: plan.toJSON() }));
      draftKept = true;
    } catch { draftKept = false; }
  }
  function dropDraft() { try { localStorage.removeItem(draftKey); } catch { /* nothing was stored */ } }

  function notice(text, { kind = 'bad', save = false } = {}) {
    // An unchanged alert must not be read out again on every retry.
    if ($('notice-text').textContent !== text) $('notice-text').textContent = text;
    $('notice').dataset.kind = kind;
    $('save-now').hidden = !save;
    $('notice').hidden = !text;
  }

  const saver = new Autosaver({
    send: () => request('save', { mode, towns: plan.toJSON() }),
    onAnswer: answer => { serverProblems = Array.isArray(answer.problems) ? answer.problems : []; },
    onChange: ({ state: status, error }) => {
      const kept = draftKept ? 'Your changes are kept in this browser.'
        : 'Your changes are only on this page, so don’t close it.';
      $('save-status').dataset.state = status;
      $('save-status').textContent = { saved: 'All changes saved', waiting: 'Changes not saved yet', saving: 'Saving…',
        failed: 'Not saved', expired: 'Not saved: link expired' }[status];
      if (status === 'failed') notice(`Not saved: ${error.message} ${kept}`, { save: true });
      if (status === 'expired') {
        notice(`${EXPIRED} ${kept}${draftKept ? ' Open the new link in this browser to use them.' : ''}`);
        syncLocks();
      }
      if (status === 'saved') { dropDraft(); if ($('notice').dataset.kind === 'bad') notice(''); }
      renderProblems();
    },
  });
  $('save-now').addEventListener('click', () => saver.flush());
  window.addEventListener('beforeunload', event => { if (saver.unsaved) event.preventDefault(); });
  document.addEventListener('visibilitychange', () => { if (document.hidden && saver.unsaved) saver.flush(); });

  function changed() {
    if ($('notice').dataset.kind === 'good') {
      notice('You changed the plan after submitting it. Submit again to send the changes.', { kind: 'info' });
    }
    keepDraft();
    saver.changed();
    renderProblems();
  }

  // --- Map ---
  const paintColor = id => { const town = plan.townOf(id); map.setColor(id, town ? townColor(town) : FREE_COLOR); };
  let strokeChanged = false;
  const map = createPlannerMap({
    parent: $('map'), world, nodes: [...plan.nodes], overview, onReady: finishLoading,
    // The part of the window between the panel and the tools.
    freeArea() {
      const panel = $('panels').getBoundingClientRect();
      const right = $('map-mode-control').getBoundingClientRect().left;
      if (panel.width > window.innerWidth * 0.8) return { x: 0, y: 0, width: right, height: Math.max(80, panel.top) };
      return { x: panel.right, y: 0, width: Math.max(80, right - panel.right), height: window.innerHeight };
    },
    painter: {
      active: () => canEditTowns() && (tool === 'add' || tool === 'remove'),
      radius: () => Number($('brush-size').value),
      start() {
        strokeChanged = false;
        if (tool === 'add' && !active) notice('Add a town first, then add nodes to it.');
        else remember();
      },
      paint(ids) {
        if (tool === 'add' && !active) return;
        const target = tool === 'add' ? active : null;
        for (const id of ids) if (plan.assign(id, target)) { strokeChanged = true; paintColor(id); }
        if (strokeChanged) scheduleCounts();
      },
      end() {
        if (strokeChanged) { renderTowns(); changed(); } else if (active || tool === 'remove') forget();
      },
      cancel() { if (active || tool === 'remove') { plan.restore(undoStack.pop()); syncUndo(); renderAll(); } },
    },
    onHover(id, event, block, painting) {
      showTooltip(painting ? null : id, event);
      showCoords(block);
    },
    onPick(id, event) {
      if (tool === 'home') setHome(id);
      else if (tool === 'move') { selectNode(id); if (id !== null) openTab($('node-tab')); }
      if (event.pointerType === 'touch') showTooltip(id, event);
    },
  });

  function remember() {
    undoStack.push(plan.snapshot());
    if (undoStack.length > 50) undoStack.shift();
    syncUndo();
  }
  function forget() { undoStack.pop(); syncUndo(); }
  function syncUndo() { $('undo').disabled = !undoStack.length || !canEditTowns(); }
  function undo() {
    if (!undoStack.length || !canEditTowns()) return;
    plan.restore(undoStack.pop());
    syncUndo();
    renderAll();
    changed();
  }
  // One change that Undo takes back, with everything on screen updated.
  function edit(action) {
    if (!canEditTowns()) return;
    remember();
    action();
    renderAll();
    changed();
  }

  function setHome(id) {
    if (!canEditTowns() || id === null) return;
    if (!active) return notice('Add a town first, then choose its home node.');
    if (!plan.nodes.has(id)) return announce('This node does not belong to the nation.');
    if (active.home === id) return;
    edit(() => plan.setHome(active, id));
    announce(`Node ${id} is now the home of ${townLabel(active)}.`);
  }

  // --- Node details ---
  const resourcesOf = id => {
    const territory = world.territories[id];
    return resourceDetails(territoryResourceKeys(territory, world.definitions), world.definitions)
      .map(({ name, sections }) => el('div', { className: 'resource-tooltip-resource' },
        el('strong', { className: 'resource-tooltip-name', textContent: name }),
        ...sections.map(([heading, entries]) => el('section', { className: 'resource-tooltip-section' },
          el('div', { className: 'resource-tooltip-heading', textContent: heading }),
          el('dl', {}, ...entries.flatMap(([item, value]) =>
            [el('dt', { textContent: item }), el('dd', { textContent: value })]))))));
  };
  const nodeName = id => world.territories[id]?.name || `#${id}`;

  // Follows the pointer, like the world map's tooltip.
  Object.assign($('node-info').style, TOOLTIP_STYLE);
  let tooltipNode = null;
  function showTooltip(id, event) {
    const box = $('node-info');
    box.hidden = id === null;
    if (id === null) { tooltipNode = null; return; }
    if (id !== tooltipNode) {
      tooltipNode = id;
      box.replaceChildren(el('strong', { className: 'resource-tooltip-name', textContent: `Territory: ${nodeName(id)}` }),
        el('p', { textContent: nodeTown(id) }), ...resourcesOf(id));
    }
    const { offsetWidth: width, offsetHeight: height } = box;
    const x = event.clientX + 16 + width > window.innerWidth ? event.clientX - 16 - width : event.clientX + 16;
    const y = Math.min(event.clientY + 16, window.innerHeight - height - 8);
    box.style.transform = `translate(${Math.max(0, x)}px, ${Math.max(0, y)}px)`;
  }

  const coordsBlock = document.createTextNode('');
  const coordsChunk = el('span', { className: 'coord-chunk' });
  $('coords').append(coordsBlock, coordsChunk);
  function showCoords(block) {
    $('coords').hidden = !block;
    if (!block) return;
    const [x, z] = block.map(Math.floor);
    coordsBlock.nodeValue = `X ${x}, Z ${z}`;
    coordsChunk.textContent = `chunk ${x >> 4}, ${z >> 4}`;
  }

  // The Node tab, laid out like the world map's Territory tab.
  let selectedNode = null;
  function selectNode(id) {
    selectedNode = id;
    if (plan.nodes.has(id)) cursor = id;
    map.setCursor(world.territories[id] ? id : null);
    renderNode();
  }
  function renderNode() {
    const id = selectedNode;
    if (id === null) {
      $('node-panel').replaceChildren(el('p', { className: 'subtitle', textContent: 'Click a node on the map with the Move tool to see its details.' }));
      return;
    }
    const territory = world.territories[id];
    const rows = [[plan.nodes.has(id) ? 'Town' : 'Owner', nodeTown(id)], ['Size', `${territory?.size ?? 0} chunks`],
      ...(territory?.core ? [['Core', `${territory.core[0]}, ${territory.core[1]}`]] : [])];
    const resources = resourcesOf(id);
    $('node-panel').replaceChildren(el('h2', { textContent: `Territory: ${nodeName(id)}` }),
      el('dl', {}, ...rows.flatMap(([name, value]) => [el('dt', { textContent: name }), el('dd', { textContent: value })])),
      el('h3', { textContent: 'Resources' }),
      ...(resources.length ? resources : [el('div', { className: 'subtitle', textContent: 'None' })]));
  }
  function nodeTown(id) {
    if (!plan.nodes.has(id)) return otherNodes.get(id) || 'Unclaimed';
    const town = plan.townOf(id);
    return town ? `${town.home === id ? 'Home of ' : ''}${townLabel(town)}` : 'Not in a town yet';
  }
  function announce(text) { $('map-announce').textContent = text; }

  // --- Side panel ---
  const cards = new Map();  // town → its elements
  const townLabel = town => town.name.trim() || `Town ${plan.towns.indexOf(town) + 1}`;

  function select(town) {
    active = town;
    for (const [other, card] of cards) card.active.checked = other === town;
    renderCounts();
    renderTool();
  }

  function buildCard(town) {
    const input = (field, label, maxLength, editable) => {
      const box = el('input', { type: 'text', value: town[field], maxLength, autocomplete: 'off', spellcheck: false });
      box.readOnly = !editable;
      box.addEventListener('input', () => {
        if (locked()) return;
        town[field] = box.value;
        renderNames();
        changed();
      });
      card[field] = box;
      return el('label', {}, label, box);
    };
    const radio = (name, label, onPick) => {
      const button = el('input', { type: 'radio', name });
      button.addEventListener('change', onPick);
      return [button, el('label', { className: 'inline' }, button, label)];
    };
    const card = { root: el('li', { className: 'town' }) };
    let activeLabel, capitalLabel;
    [card.active, activeLabel] = radio('active-town', 'Selected', () => select(town));
    [card.capital, capitalLabel] = radio('capital', 'Capital', () => edit(() => plan.setCapital(town)));
    card.count = el('p', { className: 'town-count' });
    card.home = el('p');
    const homeButton = el('button', { type: 'button', textContent: 'Choose home on map' });
    homeButton.addEventListener('click', () => { select(town); chooseTool('home'); $('map').focus(); });
    const show = el('button', { type: 'button', textContent: 'Show' });
    show.addEventListener('click', () => { select(town); if (town.count) map.fit(onMap(plan.nodesOf(town))); });
    const remove = el('button', { type: 'button', textContent: 'Remove town' });
    remove.addEventListener('click', () => {
      edit(() => { plan.removeTown(town); if (active === town) active = plan.towns[0] || null; });
      announce(`${townLabel(town)} removed. Undo brings it back.`);
      $('add-town').focus();
    });
    card.buttons = [show, homeButton, remove];
    for (const button of [homeButton, remove]) button.className = 'edit-only';
    card.root.style.setProperty('--town', `rgb(${townColor(town)})`);
    if (mode !== 'readonly') card.root.addEventListener('focusin', () => { if (active !== town) select(town); });
    if (mode !== 'edit') activeLabel.hidden = true;
    card.root.append(activeLabel, capitalLabel, input('name', 'Town name', 64, mode === 'edit'), card.count, card.home,
      input('leader', 'Leader’s Minecraft name', 16, mode !== 'readonly'),
      input('helper', 'Helper’s Minecraft name (optional)', 16, mode !== 'readonly'),
      el('div', { className: 'button-row' }, ...card.buttons));
    return card;
  }

  function renderTowns() {
    for (const [town, card] of cards) if (!plan.towns.includes(town)) { card.root.remove(); cards.delete(town); }
    if (!plan.towns.includes(active)) active = plan.towns[0] || null;
    plan.towns.forEach((town, i) => {
      if (!cards.has(town)) cards.set(town, buildCard(town));
      const card = cards.get(town);
      if ($('towns').children[i] !== card.root) $('towns').insertBefore(card.root, $('towns').children[i] || null);
      card.active.checked = town === active;
      card.capital.checked = town.capital;
      card.home.textContent = town.home === null ? 'Home node: none' : `Home node: ${town.home}`;
      for (const field of ['name', 'leader', 'helper']) if (card[field].value !== town[field]) card[field].value = town[field];
    });
    renderNames();
    renderCounts();
  }

  // The node core nearest the middle of a group of nodes, which may straddle the edge of the world.
  function middleCore(nodes) {
    const cores = nodes.map(map.core).filter(Boolean);
    if (!cores.length) return null;
    const offsets = cores.map(([x, z]) => [wrapX(x - cores[0][0], MAP_BOUNDS[0], MAP_BOUNDS[0] + WORLD_WIDTH), z]);
    const [middleX, middleZ] = [0, 1].map(axis => offsets.reduce((sum, offset) => sum + offset[axis], 0) / offsets.length);
    const distances = offsets.map(([x, z]) => Math.hypot(x - middleX, z - middleZ));
    return cores[distances.indexOf(Math.min(...distances))];
  }

  // Everything that shows a town's name.
  function renderNames() {
    const placed = plan.towns.flatMap(town => {
      const position = town.home !== null ? map.core(town.home) : middleCore(plan.nodesOf(town));
      return position ? [{ town: townLabel(town), position, home: town.home !== null, capital: town.capital }] : [];
    });
    // A capital without a home has no star yet, so its name stands alone.
    const starred = placed.filter(({ home, capital }) => home && capital);
    const named = placed.filter(place => !starred.includes(place));
    map.setTowns({ named, marked: named.filter(({ home }) => home), capitals: starred, stars: starred });
    for (const [town, card] of cards) {
      card.active.setAttribute('aria-label', `Select ${townLabel(town)}`);
      card.capital.setAttribute('aria-label', `Make ${townLabel(town)} the capital`);
      card.buttons.forEach(button => button.setAttribute('aria-label', `${button.textContent}: ${townLabel(town)}`));
    }
    renderNode();
    renderTool();
  }

  let countsFrame = null;
  function scheduleCounts() {
    countsFrame ??= requestAnimationFrame(() => { countsFrame = null; renderCounts(); });
  }
  function renderCounts() {
    const left = plan.unassignedCount;
    $('summary').textContent = `${total} ${total === 1 ? 'node' : 'nodes'}. ${left ? `${left} not in a town yet.` : 'All are in a town.'}`;
    $('find-unassigned').disabled = !left;
    $('fill-unassigned').disabled = !left || !active || !canEditTowns();
    for (const [town, card] of cards) {
      const needed = nodesNeeded(town.count, total);
      const ok = meetsShare(town.count, total);
      card.count.dataset.short = String(!ok);
      card.count.textContent = `${town.count} ${town.count === 1 ? 'node' : 'nodes'}, ${sharePercent(town.count, total)} of the nation`
        + (ok ? '' : `. Needs ${needed} more for 20%.`);
    }
  }

  // The server judges saved plans. Until a change is saved, the page's own
  // checks stand in, next to the server problems that only it can check.
  function currentProblems() {
    if (!saver.unsaved) return serverProblems;
    const names = new Set(plan.towns.map(town => town.name.trim()));
    return [...planProblems(plan, { mode, otherNodes, neighborsOf }),
      ...serverProblems.filter(problem => !LOCAL_CODES.has(problem.code) && (problem.town == null || names.has(problem.town)))];
  }
  function renderProblems() {
    const problems = currentProblems();
    const blocking = problems.filter(problem => problem.level !== 'warn');
    const warnings = problems.filter(problem => problem.level === 'warn');
    $('problems').replaceChildren(...[...blocking, ...warnings].map(problem => {
      const item = el('li', {}, el('strong', { textContent: problem.level === 'warn' ? 'Warning' : 'Must fix' }),
        `${problem.town ? `${problem.town}: ` : ''}${problem.message}`);
      item.dataset.level = problem.level === 'warn' ? 'warn' : 'block';
      return item;
    }), ...(problems.length ? [] : [el('li', { textContent: 'None' })]));
    $('problems-tab').textContent = problems.length ? `Problems (${problems.length})` : 'Problems';
    $('submit').disabled = locked() || blocking.length > 0;
    $('submit-hint').textContent = mode === 'readonly' || !blocking.length ? ''
      : `${blocking.length} ${blocking.length === 1 ? 'problem' : 'problems'} to fix before you can submit.`;
  }

  function renderAll() {
    for (const id of plan.nodes) paintColor(id);
    renderTowns();
    renderProblems();
  }

  function syncLocks() {
    for (const input of $('towns').querySelectorAll('input')) {
      if (input.type === 'radio') input.disabled = mode !== 'edit' || (locked() && input.name === 'capital');
      else if (input.type === 'text' && mode !== 'readonly') input.disabled = locked();
    }
    for (const control of [...$('towns').querySelectorAll('button.edit-only'), $('add-town'), ...tools]) {
      control.disabled = !canEditTowns();
    }
    syncUndo();
    renderCounts();
    renderProblems();
    renderTool();
  }

  // --- Controls ---
  const tools = [...document.querySelectorAll('[data-tool]')];
  function chooseTool(next) {
    tool = next;
    for (const button of tools) button.setAttribute('aria-pressed', String(button.dataset.tool === next));
    $('map').toggleAttribute('data-paint', next !== 'move');
    renderTool();
  }
  // Says what the pointer does now, next to the tools.
  function renderTool() {
    const town = active ? townLabel(active) : null;
    $('tool-text').textContent = {
      move: 'Move map', remove: 'Remove nodes from towns',
      add: town ? `Add nodes to ${town}` : 'Add nodes: add a town first',
      home: town ? `Set home of ${town}` : 'Set home: add a town first',
    }[tool];
    $('brush').hidden = tool !== 'add' && tool !== 'remove';
  }
  for (const button of tools) button.addEventListener('click', () => chooseTool(button.dataset.tool));
  $('undo').addEventListener('click', undo);
  $('show-resources').addEventListener('click', event => {
    const show = event.currentTarget.getAttribute('aria-pressed') !== 'true';
    event.currentTarget.setAttribute('aria-pressed', String(show));
    map.setResources(show);
  });
  $('zoom-in').addEventListener('click', () => map.zoomBy(0.75));
  $('zoom-out').addEventListener('click', () => map.zoomBy(-0.75));
  const onMap = ids => ids.filter(id => world.territories[id]);
  $('zoom-nation').addEventListener('click', () => map.fit(onMap([...plan.nodes])));
  $('add-town').addEventListener('click', () => {
    edit(() => {
      active = plan.addTown();
      if (plan.towns.length === 1) active.capital = true;
    });
    cards.get(active)?.name.focus();
    if (tool === 'move') chooseTool('add');
  });
  $('fill-unassigned').addEventListener('click', () => {
    if (active) edit(() => { for (const id of plan.unassigned()) plan.assign(id, active); });
  });
  $('find-unassigned').addEventListener('click', () => {
    const left = plan.unassigned();
    if (!left.length) return;
    const next = left[(left.indexOf(cursor) + 1) % left.length];
    if (world.territories[next]) map.fit([next, ...neighborsOf(next).filter(id => world.territories[id])]);
    moveCursor(next);
  });

  // --- Keyboard on the map ---
  function moveCursor(id) {
    selectNode(id);
    map.reveal(id);
    const resources = territoryResourceKeys(world.territories[id], world.definitions);
    announce(`Node ${id}. ${nodeTown(id)}. ${resources.length ? `Resources: ${resources.join(', ')}` : 'No resources'}.`);
  }
  const ARROWS = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] };
  $('map').addEventListener('keydown', event => {
    if (event.ctrlKey || event.metaKey || event.altKey) return;
    if (event.key === '+' || event.key === '=') map.zoomBy(0.5);
    else if (event.key === '-') map.zoomBy(-0.5);
    else if (ARROWS[event.key]) {
      const [dx, dz] = ARROWS[event.key];
      if (cursor === null) moveCursor(active?.home ?? onMap([...plan.nodes])[0]);
      else {
        const [x, z] = map.core(cursor) || [0, 0];
        let best = null, bestCost = Infinity;
        for (const id of plan.nodes) {
          const core = id !== cursor && map.core(id);
          if (!core) continue;
          const ox = wrapX(core[0] - x, MAP_BOUNDS[0], MAP_BOUNDS[0] + WORLD_WIDTH), oz = core[1] - z;
          const ahead = ox * dx + oz * dz, aside = Math.abs(ox * dz + oz * dx);
          if (ahead > 0 && aside <= ahead && ahead + 2 * aside < bestCost) { best = id; bestCost = ahead + 2 * aside; }
        }
        if (best !== null) moveCursor(best);
      }
    } else if ((event.key === 'Enter' || event.key === ' ') && cursor !== null) {
      if (tool === 'home') setHome(cursor);
      else if (tool !== 'move' && canEditTowns()) {
        if (tool === 'add' && !active) notice('Add a town first, then add nodes to it.');
        else if (plan.townOf(cursor) !== (tool === 'add' ? active : null)) {
          edit(() => plan.assign(cursor, tool === 'add' ? active : null));
        }
        announce(`Node ${cursor}. ${nodeTown(cursor)}.`);
      }
    } else return;
    event.preventDefault();
  });
  window.addEventListener('keydown', event => {
    // In a text field, Undo belongs to the text.
    if ((event.ctrlKey || event.metaKey) && !event.shiftKey && event.key.toLowerCase() === 'z'
      && event.target.type !== 'text') { event.preventDefault(); undo(); }
  });

  $('submit').addEventListener('click', async () => {
    submitting = true;
    syncLocks();
    try {
      // The server must hold exactly the plan that is being submitted.
      if (!await saver.flush()) return;
      const answer = await request('submit', { mode, towns: plan.toJSON() });
      if (answer.submitted === true) {
        serverProblems = serverProblems.filter(problem => problem.level === 'warn');
        notice(answer.applied ? 'Done. The new leaders and helpers count from now on.'
          : 'Submitted. Staff will review the plan and answer in your ticket.', { kind: 'good' });
      } else {
        serverProblems = Array.isArray(answer.problems) ? answer.problems : [];
        notice('Not submitted. Fix the problems in the list and submit again.');
      }
    } catch (error) {
      if (error.status === 410) saver.report('expired', error);
      else notice(`Not submitted: ${error.message}`);
    } finally {
      submitting = false;
      syncLocks();
    }
  });

  // --- First paint ---
  if (mode === 'names') $('submit').textContent = 'Apply changes';
  if (mode === 'readonly') {
    $('save-status').hidden = true;
    $('submit').hidden = true;
  } else $('save-status').textContent = 'All changes saved';
  if (mode === 'readonly' && Array.isArray(state.approvedTowns)) {
    const { nodes, lines } = planChanges(plan, state.approvedTowns);
    map.setChanged(nodes);
    $('changes-tab').hidden = false;
    openTab($('changes-tab'));
    $('changes-list').replaceChildren(...(lines.length ? lines : ['None']).map(line => el('li', { textContent: line })));
    $('changes-text').textContent = nodes.length ? `${nodes.length} changed nodes have a white outline with a black edge on the map.`
      : 'No node changed its town.';
  }
  renderAll();
  syncLocks();
  if (mode !== 'readonly') offerDraft();

  function offerDraft() {
    let draft = null;
    try { draft = JSON.parse(localStorage.getItem(draftKey)); } catch { /* an unreadable draft is no draft */ }
    if (!Array.isArray(draft?.towns) || draft.worldUrl !== state.worldUrl
      || JSON.stringify(draft.towns) === JSON.stringify(plan.toJSON())) return;
    $('draft-text').textContent = `This browser has changes to this plan from ${new Date(draft.at).toLocaleString()} that never reached the server.`;
    // Closing without a choice would let the next change overwrite them.
    $('draft').addEventListener('cancel', event => event.preventDefault());
    $('draft-use').addEventListener('click', () => {
      $('draft').close();
      if (mode === 'names') {
        for (const town of plan.towns) {
          const old = draft.towns.find(other => other.name === town.name.trim());
          if (old) Object.assign(town, { leader: old.leader || '', helper: old.helper || '' });
        }
      } else plan = new Plan([...plan.nodes], draft.towns);
      active = plan.towns[0] || null;
      renderAll();
      syncLocks();
      changed();
    });
    $('draft-drop').addEventListener('click', () => { $('draft').close(); dropDraft(); });
    $('draft').showModal();
  }
}

start();

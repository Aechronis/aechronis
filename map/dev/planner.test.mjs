import assert from 'node:assert/strict';
import test from 'node:test';
import { Plan, meetsShare, nodesNeeded, sharePercent, planProblems, planChanges, groupCount } from '../js/planner-plan.mjs';
import { Autosaver } from '../js/planner-save.mjs';

const range = (from, to) => Array.from({ length: to - from }, (_, i) => from + i);
const line = id => [id - 1, id + 1];
const town = (name, nodes, extra = {}) => ({ name, nodes, home: nodes[0], leader: `${name}_lead`, helper: null, capital: false, ...extra });
const codes = (plan, options) => planProblems(plan, options).map(problem => problem.code);

test('the 20% rule counts whole nodes', () => {
  assert.equal(meetsShare(3, 15), true);
  assert.equal(meetsShare(2, 15), false);
  assert.equal(meetsShare(651, 3252), true);
  assert.equal(meetsShare(650, 3252), false);
  assert.equal(nodesNeeded(650, 3252), 1);
  assert.equal(nodesNeeded(651, 3252), 0);
  assert.equal(sharePercent(650, 3252), '19.9%');
  for (let nation = 1; nation < 400; nation++) for (let nodes = 0; nodes <= nation; nodes++) {
    assert.equal(nodesNeeded(nodes, nation) === 0, meetsShare(nodes, nation));
  }
});

test('a node belongs to one town and losing the home node clears it', () => {
  const plan = new Plan(range(0, 10), [town('A', range(0, 5)), town('B', range(5, 10))]);
  const [a, b] = plan.towns;
  plan.assign(0, b);
  assert.deepEqual([a.count, b.count, a.home], [4, 6, null]);
  assert.equal(plan.assign(99, a), false);
  const before = plan.snapshot();
  plan.removeTown(b);
  a.name = 'Renamed';
  assert.equal(plan.unassignedCount, 6);
  plan.restore(before);
  assert.deepEqual([plan.towns.length, b.count, a.name, plan.unassignedCount], [2, 6, 'Renamed', 0]);
  assert.deepEqual(plan.toJSON()[1].nodes, [0, 5, 6, 7, 8, 9]);
});

test('problems', () => {
  const good = [town('A', range(0, 12), { capital: true }), town('B', range(12, 15))];
  assert.deepEqual(codes(new Plan(range(0, 15), good), { neighborsOf: line }), []);
  assert.deepEqual(codes(new Plan(range(0, 16), good), { neighborsOf: line }), ['unassigned', 'share']);
  const bad = new Plan(range(0, 10), [town('A', [0, 1, 5], { leader: 'x', helper: 'X' }), town('a ', [2, 3, 4, 6, 7, 8, 9])]);
  assert.deepEqual(codes(bad, { neighborsOf: line, otherNodes: new Set([-1]) }),
    ['capital', 'town-duplicate', 'connected', 'border', 'connected', 'player-duplicate']);
  assert.deepEqual(codes(bad, { mode: 'names' }), ['player-duplicate']);
  assert.equal(groupCount(range(0, 5000), line), 1);
});

test('changes since the approved plan', () => {
  const plan = new Plan(range(0, 10), [town('A', range(0, 6)), town('New', range(6, 10))]);
  const { nodes, lines } = planChanges(plan, [town('A', range(0, 5)), town('Old', [6, 7, 8, 9, 5], { leader: 'z' })]);
  assert.deepEqual(nodes, [5]);
  assert.deepEqual(lines, ['A: 1 nodes added, 0 removed', 'New: renamed from Old', 'New: 0 nodes added, 1 removed',
    'New: leader z is now New_lead']);
});

test('saving retries, keeps edits made meanwhile, and stops when expired', async () => {
  const states = [], answers = [];
  let next;
  const saver = new Autosaver({ send: () => next(), onChange: ({ state }) => states.push(state), onAnswer: a => answers.push(a), delay: 1e6 });
  next = async () => { throw Object.assign(new Error('down'), { status: 500 }); };
  saver.changed();
  assert.equal(await saver.flush(), false);
  assert.equal(saver.unsaved, true);
  next = async () => { await null; saver.changed(); return 'old'; };
  assert.equal(await saver.flush(), false);
  assert.deepEqual(answers, []);
  next = async () => 'new';
  assert.equal(await saver.flush(), true);
  assert.deepEqual(answers, ['new']);
  next = async () => { throw Object.assign(new Error('gone'), { status: 410 }); };
  saver.changed();
  assert.equal(await saver.flush(), false);
  assert.deepEqual([saver.state, saver.unsaved], ['expired', true]);
  clearTimeout(saver.timer);
  assert.deepEqual(states, ['waiting', 'saving', 'failed', 'saving', 'waiting', 'saving', 'saved',
    'waiting', 'saving', 'expired']);
});

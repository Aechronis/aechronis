import { cpSync } from 'node:fs';
import { resolve } from 'node:path';
import { defineConfig } from 'vite';
import { plannerMock } from './dev/planner-mock.mjs';

// PLANNER_BOT=1 sends the town planner to a bot running on this computer instead of the mock.
const bot = process.env.PLANNER_BOT;

export default defineConfig({
  base: './',
  build: { rolldownOptions: { input: ['index.html', 'planner.html'], output: { codeSplitting: {
    groups: [{ name: 'vendor', test: /node_modules/ }],
  } } } },
  // Production nginx proxies /api/ to the game server's localhost endpoint.
  server: { watch: { ignored: ['**/nodes/**'] }, proxy: { '/api': 'http://127.0.0.1:8125', ...(bot && { '/paste': 'http://127.0.0.1:8766' }) } },
  plugins: [!bot && plannerMock(), {
    // Keep the live data feed at its existing path. Vite serves it directly in
    // development; copy a snapshot for static hosting without bundling JSON.
    name: 'nodes-data',
    writeBundle({ dir }) { cpSync('nodes', resolve(dir, 'nodes'), { recursive: true }); },
  }],
});

import { defineConfig } from 'vitepress'
import { existsSync, readdirSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import { execFileSync } from 'node:child_process'

const iterationsDir = fileURLToPath(new URL('../src/iterations/', import.meta.url))
// One entry per folder in src/iterations. "current": true in iteration.json puts
// that iteration in the top bar and first in the sidebar; the rest are archives.
const pages = [
  ['overview', 'Overview'], ['server-updates', 'Server updates'], ['weapons', 'Weapons'], ['combat', 'Weapons'], ['vehicles', 'Vehicles'], ['vehicle-guide', 'Siege engines'],
    ['buildings', 'Buildings'], ['stats', 'Stats'], ['war-maps', 'Maps'],
]
// Newest first; an iteration missing here goes on top.
const iterationOrder = ['blood-and-iron', 'victorian-era', 'a-new-millenium']
const iterations = readdirSync(iterationsDir, { withFileTypes: true })
  .filter(entry => entry.isDirectory() && !entry.name.startsWith('.')
    && pages.some(([page]) => existsSync(join(iterationsDir, entry.name, `${page}.md`))))
  .sort((a, b) => iterationOrder.indexOf(a.name) - iterationOrder.indexOf(b.name))
  .map(entry => {
    const { title, current } = JSON.parse(readFileSync(join(iterationsDir, entry.name, 'iteration.json'), 'utf8'))
    if (typeof title !== 'string' || !title.trim()) {
      throw new Error(`Missing iteration title: ${entry.name}/iteration.json`)
    }
    const items = pages
      .filter(([page]) => existsSync(join(iterationsDir, entry.name, `${page}.md`)))
      .map(([page, text]) => ({ text, link: `/iterations/${entry.name}/${page}` }))
    // The live stats page belongs to whichever iteration is running.
    if (current) {
      const maps = items.findIndex(item => item.text === 'Maps')
      items.splice(maps < 0 ? items.length : maps, 0, { text: 'Stats', link: '/stats' })
    }
    return { text: title, current: current === true, items }
  })
const current = iterations.find(iteration => iteration.current)
const archives = iterations.filter(iteration => iteration !== current)
  .map(({ text, items }) => ({ text, collapsed: true, items }))

export default defineConfig({
  title: 'Aechronis',
  description: 'Guides and rules for the Aechronis Minecraft server.',
  lang: 'en',
  srcDir: 'src',
  // Render the date, author, and commit together in the custom footer.
  lastUpdated: false,
  transformPageData(page) {
    if (page.frontmatter.lastUpdated === false) return
    const source = page.relativePath === 'index.md' ? 'info.md' : page.relativePath
    const sourceDir = fileURLToPath(new URL('../src/', import.meta.url))
    const commit = execFileSync('git', [
      'log', '-1', '--format=%H%n%cs%n%aN', '--', source,
    ], { cwd: sourceDir, encoding: 'utf8' }).trim()
    // Uncommitted pages have no published revision yet.
    if (!commit) return
    const [hash, date, author] = commit.split('\n')
    page.gitRevision = { hash, date, author }
  },
  cleanUrls: true,
  head: [['link', { rel: 'icon', type: 'image/png', href: '/favicon.png' }]],
  themeConfig: {
    footer: {
      message: 'The Aechronis server is in no way affiliated with Mojang Studios, nor should it be considered a company endorsed by Mojang Studios. Any contributions or purchases made on this store goes to the Aechronis team.',
      copyright: 'For support or a purchase history, please send us a ticket in <a href="https://discord.aechronis.net/">our discord</a>.',
    },
    editLink: {
      pattern: ({ relativePath }) => {
        // The home page includes info.md; edit the actual content source.
        const path = relativePath === 'index.md' ? 'info.md' : relativePath
        return `https://github.com/Aechronis/aechronis/edit/master/site/src/${path}`
      },
      text: 'Edit page',
    },
    nav: [
      ...(current ? [{ text: current.text, items: current.items }] : []),
      { text: 'Wiki', link: '/info' },
      { text: 'Rules', link: '/rules' },
      { text: 'Stats', link: '/stats' },
      { text: 'Bans', link: '/bans' },
      { text: 'Store', link: '/store' },
      { text: 'Map', link: 'https://map.aechronis.net/' },
    ],
    sidebar: [
      ...(current ? [{ text: current.text, collapsed: false, items: current.items }] : []),
      {
        text: 'Getting Started',
        collapsed: false,
        items: [
          {
            text: 'Server info',
            link: '/info'
          },
          {
            text: 'Your first day',
            link: '/guide'
          },
          {
            text: 'Commands guide',
            link: '/wiki/start/commands'
          },
          {
            text: 'Glossary',
            link: '/wiki/start/glossary'
          },
          {
            text: 'Support and staff',
            link: '/wiki/start/support'
          }
        ]
      },
      {
        text: 'Towns and Nations',
        collapsed: true,
        items: [
          {
            text: 'Territories (nodes)',
            link: '/wiki/towns/territories'
          },
          {
            text: 'Web map',
            link: '/wiki/towns/web-map'
          },
          {
            text: 'Managing a town',
            link: '/wiki/towns/managing'
          },
          {
            text: 'Joining a town or nation',
            link: '/wiki/towns/joining'
          },
          {
            text: 'Nation applications',
            link: '/wiki/towns/nation-applications'
          }
        ]
      },
      {
        text: 'Territory Tiers and Building',
        collapsed: true,
        items: [
          {
            text: 'Nodesweeps',
            link: '/wiki/territory/nodesweeps'
          },
          {
            text: 'Tier benefits',
            link: '/territory-tiers'
          },
          {
            text: 'Resource pack',
            link: '/wiki/territory/resource-pack'
          },
          {
            text: 'Buildings',
            link: '/buildings'
          }
        ]
      },
      {
        text: 'War',
        collapsed: true,
        items: [
          {
            text: 'How war works',
            link: '/wiki/war/how-war-works'
          },
          {
            text: 'Placing caps',
            link: '/wiki/war/placing-caps'
          },
          {
            text: 'Captured towns',
            link: '/wiki/war/captured-towns'
          },
          {
            text: 'After the war',
            link: '/wiki/war/after'
          },
          {
            text: 'Warzones',
            link: '/wiki/war/warzones'
          }
        ]
      },
      {
        text: 'Server Features',
        collapsed: true,
        items: [
          {
            text: 'Elevators',
            link: '/wiki/features/elevators'
          },
          {
            text: 'Colonization',
            link: '/colonization'
          },
          {
            text: 'Farming and food',
            link: '/wiki/features/farming'
          },
          {
            text: 'Death, respawning and combat logging',
            link: '/wiki/features/death'
          },
          {
            text: 'Duels',
            link: '/wiki/features/duels'
          },
          {
            text: 'King of the Hill',
            link: '/wiki/features/koth'
          },
          {
            text: 'Regenerating ores',
            link: '/wiki/features/ores'
          },
          {
            text: 'Warps',
            link: '/wiki/features/warps'
          },
          {
            text: 'Portable crafting and ender chest',
            link: '/wiki/features/portable'
          },
          {
            text: 'Block shop',
            link: '/wiki/features/blockshop'
          },
          {
            text: 'Gems and gem shop',
            link: '/wiki/features/gems'
          },
          {
            text: 'Mining boost',
            link: '/wiki/features/mining-boost'
          },
          {
            text: 'Crates and keys',
            link: '/wiki/features/crates'
          },
          {
            text: '/store in game',
            link: '/wiki/features/store'
          },
          {
            text: 'Discord account linking',
            link: '/wiki/features/discord-linking'
          },
          {
            text: 'Settings',
            link: '/wiki/features/settings'
          },
          {
            text: 'Hats',
            link: '/wiki/features/hats'
          },
          {
            text: 'Music discs',
            link: '/wiki/features/music'
          },
          {
            text: 'Custom images',
            link: '/wiki/features/images'
          }
        ]
      },
      { text: 'Rules', link: '/rules' },
      { text: 'Bans', link: '/bans' },
      { text: 'Iteration Archives', collapsed: true, items: archives },
    ],
    search: { provider: 'local' },
    outline: [2, 3],
    socialLinks: [{ icon: 'github', link: 'https://github.com/aechronis/' }],
  },
})

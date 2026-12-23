<script setup>
import { computed, onMounted, ref } from 'vue'
import { createTebexClient, loadCheckout, secureUrl } from './tebex.mjs'

// Tebex Headless API public token
const token = '13113-63c5f6366fb86475cf2f5d191ad909903b062ce1'
const client = createTebexClient(token)

// Rank copy that Tebex does not hold, keyed by package name. Prices always come from Tebex.
// A rank missing here still renders, using the bullet list from its Tebex description.
const RANK_COPY = {
  Supporter: { plus: '', perks: ['Supporter title in-game and on Discord', '/craft and /nick', '750 gems', '5 KOTH + 5 Vehicle crates', 'Queue priority level 1', 'Leader launch', 'Image on map permission', 'Supporter chat on Discord'] },
  'Supporter+': { plus: 'Everything in Supporter, plus:', perks: ['Supporter+ title', 'Coloured /nick, /tfly, /lore', '2,000 gems', '10 KOTH + 10 Vehicle crates', 'Queue priority level 2', 'Priority tickets'] },
  VIP: { plus: 'Everything in Supporter+, plus:', perks: ['VIP title', '/ec', 'Instant KOTH warps', '5,000 gems', '20 KOTH + 15 Vehicle crates', 'Queue priority level 3', 'Bypass the queue when the server is full', 'Direct line to server ownership on Discord'] },
  Legend: { plus: 'Everything in VIP, plus:', perks: ['8,000 gems', '40 KOTH + 20 Vehicle crates', 'Instant queue bypass', 'Early access to in-development iterations', 'Input on future iteration themes'] },
}
const FEATURED = 'VIP'
// true = included, false = not included, string = shown as text. Columns follow the rank order above.
const COMPARE = [
  ['Title in-game and on Discord', ['Supporter', 'Supporter+', 'VIP', 'Legend']],
  ['Gems', ['750', '2,000', '5,000', '8,000']],
  ['KOTH crates', ['5', '10', '20', '40']],
  ['Vehicle crates', ['5', '10', '15', '20']],
  ['Queue priority', ['Level 1', 'Level 2', 'Level 3', 'Level 3']],
  ['Bypass queue', [false, false, 'When server is full', 'Instant']],
  ['/craft', [true, true, true, true]],
  ['/nick', ['Plain', 'Coloured', 'Coloured', 'Coloured']],
  ['/tfly and /lore', [false, true, true, true]],
  ['/ec', [false, false, true, true]],
  ['Instant KOTH warps', [false, false, true, true]],
  ['Leader launch', [true, true, true, true]],
  ['Image on map', [true, true, true, true]],
  ['Supporter chat on Discord', [true, true, true, true]],
  ['Priority tickets', [false, true, true, true]],
  ['Direct line to server ownership', [false, false, true, true]],
  ['Early access to new iterations', [false, false, false, true]],
  ['Input on iteration themes', [false, false, false, true]],
]

const packages = ref([])
const selected = ref([])
const username = ref('')
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const returned = ref(false)
const basket = ref(null)
const checkoutReady = ref(false)
let tebex

const byOrder = (a, b) => a.order - b.order
const categoryName = item => item.category?.name || 'Packages'
const validName = computed(() => /^[A-Za-z0-9_]{3,16}$/.test(username.value))
const nameError = computed(() => username.value.length > 0 && !validName.value)
const lock = computed(() => busy.value || !!basket.value)

const rankItems = computed(() => packages.value.filter(item => categoryName(item) === 'Ranks').sort(byOrder).map((item, index) => ({ ...item, tier: index + 1 })))
const gemItems = computed(() => {
  const items = packages.value.filter(item => categoryName(item) === 'Gems').sort(byOrder).map(item => {
    const amount = Number(item.name.match(/[\d,]+/)?.[0].replace(/,/g, ''))
    return { ...item, rate: amount && item.total_price ? Math.round(amount / item.total_price) : 0 }
  })
  const best = Math.max(0, ...items.map(item => item.rate))
  return items.map(item => ({ ...item, best: best > 0 && item.rate === best && items.length > 1 }))
})
const otherSections = computed(() => {
  const names = [...new Set(packages.value.map(categoryName))].filter(name => name !== 'Ranks' && name !== 'Gems')
  return names.map(name => ({ name, items: packages.value.filter(item => categoryName(item) === name).sort(byOrder) }))
})
const showCompare = computed(() => rankItems.value.length === COMPARE[0][1].length && rankItems.value.every((item, index) => item.name === COMPARE[0][1][index]))
const cart = computed(() => selected.value.map(id => packages.value.find(item => item.id === id)).filter(Boolean))
const total = computed(() => cart.value.reduce((sum, item) => sum + item.total_price, 0))
const currency = computed(() => cart.value[0]?.currency || packages.value[0]?.currency || 'USD')
const countText = computed(() => cart.value.length === 1 ? '1 item' : `${cart.value.length} items`)
const checkoutUrl = computed(() => secureUrl(basket.value?.links?.checkout))

function money(amount, code = currency.value, whole = true) {
  const fraction = whole && Number.isInteger(amount) ? 0 : 2
  return new Intl.NumberFormat(undefined, { style: 'currency', currency: code, minimumFractionDigits: fraction, maximumFractionDigits: fraction }).format(amount)
}

function perksFrom(html) {
  const document = new DOMParser().parseFromString(html || '', 'text/html')
  return [...document.querySelectorAll('li')].map(node => node.textContent.trim()).filter(Boolean)
}

function rankCopy(item) {
  return RANK_COPY[item.name] || { plus: '', perks: item.perks }
}

function flag(item, kind) {
  if (selected.value.includes(item.id)) return 'In basket'
  if (kind === 'rank' && item.name === FEATURED) return 'Most popular'
  if (kind === 'gem' && item.best) return 'Best value'
  return ''
}

async function loadPackages() {
  if (!token) return
  loading.value = true
  error.value = ''
  try {
    const result = await client.packages()
    if (!Array.isArray(result)) throw new Error('The store could not load its packages. Please try again.')
    packages.value = result.map(item => ({ ...item, perks: perksFrom(item.description) }))
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : 'The store is unavailable. Please try again.'
  } finally { loading.value = false }
}

function editBasket() {
  basket.value = null
  checkoutReady.value = false
  error.value = ''
}

function toggle(item) {
  if (lock.value) return
  const rank = categoryName(item) === 'Ranks'
  // One rank per order: choosing a rank replaces any rank already in the basket.
  const rest = selected.value.filter(id => id !== item.id && !(rank && rankItems.value.some(other => other.id === id)))
  selected.value = selected.value.includes(item.id) ? rest : [...rest, item.id]
}

async function prepare() {
  if (busy.value || !validName.value || !cart.value.length) return
  busy.value = true
  error.value = ''
  basket.value = null
  checkoutReady.value = false
  try {
    const returnUrl = new URL(window.location.href)
    returnUrl.search = ''
    returnUrl.hash = ''
    basket.value = await client.prepare(username.value.trim(), selected.value, returnUrl.href)
    tebex = await loadCheckout()
    checkoutReady.value = true
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : 'Checkout is unavailable. Please try again.'
  } finally { busy.value = false }
}

function launch() {
  if (!checkoutReady.value || !basket.value) return
  try {
    // Keep launch synchronous with the click so mobile popups are not blocked.
    tebex.checkout.init({ ident: basket.value.ident, theme: 'auto' })
    tebex.checkout.launch()
  } catch {
    error.value = 'The payment window could not open. Use the secure checkout link below.'
  }
}

onMounted(() => {
  returned.value = new URLSearchParams(window.location.search).get('checkout') === 'returned'
  loadPackages()
})
</script>

<template>
  <div class="st">
    <div v-if="returned" role="status" class="st-note st-ok">
      <svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="10" /><path d="m8 12 3 3 5-6" /></svg>
      <div class="st-grow">
        <strong>Thanks for supporting Aechronis</strong>
        <div class="st-muted">Your purchase is delivered in-game once Tebex confirms the payment. For your Discord rank role, run <code>/discord link</code> in-game. Nothing arrived? Open a ticket on <a href="https://discord.aechronis.net/">our Discord</a>.</div>
      </div>
      <button type="button" class="st-icon" aria-label="Dismiss" @click="returned = false">
        <svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M6 6l12 12M18 6 6 18" /></svg>
      </button>
    </div>

    <h1>Aechronis Store</h1>

    <p v-if="!token" class="st-note">The store is not open yet. Please check back soon.</p>
    <template v-else>
      <p v-if="error" role="alert" class="st-note st-bad">{{ error }}</p>
      <p v-if="loading" role="status">Loading packages…</p>
      <button v-else-if="!packages.length && error" type="button" class="st-btn" @click="loadPackages">Try again</button>
      <p v-else-if="!packages.length">There are no packages available right now.</p>

      <div v-else class="st-layout">
        <div class="st-main">
          <section v-if="rankItems.length" class="st-card" aria-labelledby="ranks-h">
            <div class="st-head">
              <h2 id="ranks-h">Ranks</h2>
              <span class="st-muted">Permanent. Each tier includes everything below it. One rank per order.</span>
            </div>
            <div class="st-ranks">
              <article v-for="item in rankItems" :key="item.id" class="st-pkg" :class="{ on: selected.includes(item.id), feat: item.name === FEATURED }">
                <span v-if="flag(item, 'rank')" class="st-badge st-flag" :class="{ ok: false }">{{ flag(item, 'rank') }}</span>
                <div class="st-row">
                  <h3>{{ item.name }}</h3>
                  <span class="st-tier">Tier {{ item.tier }}</span>
                </div>
                <div class="st-crowns" role="img" :aria-label="`${item.tier} ${item.tier === 1 ? 'crown' : 'crowns'}`">
                  <svg v-for="n in item.tier" :key="n" aria-hidden="true" width="34" height="34" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M3 8l4 4 5-7 5 7 4-4-2 11H5z" /></svg>
                </div>
                <div class="st-price">{{ money(item.total_price, item.currency) }}</div>
                <div v-if="rankCopy(item).plus" class="st-plus">
                  <svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6"><path d="M12 5v14M5 12h14" /></svg>
                  <span>{{ rankCopy(item).plus }}</span>
                </div>
                <div v-else class="st-plus-gap" aria-hidden="true"></div>
                <ul class="st-perks">
                  <li v-for="perk in rankCopy(item).perks" :key="perk">
                    <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3"><path d="m5 12 5 5 9-10" /></svg>
                    <span>{{ perk }}</span>
                  </li>
                </ul>
                <button type="button" class="st-btn" :class="{ primary: item.name === FEATURED && !selected.includes(item.id), active: selected.includes(item.id) }" :disabled="lock" :aria-pressed="selected.includes(item.id)" @click="toggle(item)">
                  {{ selected.includes(item.id) ? 'Remove' : 'Add to basket' }}
                </button>
              </article>
            </div>
          </section>

          <section v-if="gemItems.length" class="st-card" aria-labelledby="gems-h">
            <div class="st-head">
              <h2 id="gems-h">Gems</h2>
              <span class="st-muted">Spend with <code>/gemshop</code> on boosts, haste, crates and pastes. Gems carry over between iterations.</span>
            </div>
            <div class="st-grid">
              <article v-for="item in gemItems" :key="item.id" class="st-gem" :class="{ on: selected.includes(item.id) }">
                <div class="st-gemicon">
                  <svg aria-hidden="true" width="28" height="28" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M6 3h12l4 6-10 12L2 9z" /><path d="M2 9h20M12 21 8 9l4-6 4 6z" /></svg>
                </div>
                <div class="st-grow">
                  <div class="st-title">
                    <h3>{{ item.name }}</h3>
                    <span v-if="flag(item, 'gem')" class="st-badge" :class="selected.includes(item.id) ? 'solid' : 'okb'">{{ flag(item, 'gem') }}</span>
                  </div>
                  <div class="st-gprice">{{ money(item.total_price, item.currency) }}</div>
                  <div v-if="item.rate" class="st-muted st-small">{{ item.rate }} gems per {{ money(1, item.currency) }}</div>
                </div>
                <button type="button" class="st-btn st-full" :class="{ primary: !selected.includes(item.id), active: selected.includes(item.id) }" :disabled="lock" :aria-pressed="selected.includes(item.id)" :aria-label="`${selected.includes(item.id) ? 'Remove' : 'Add'} ${item.name} ${selected.includes(item.id) ? 'from' : 'to'} basket`" @click="toggle(item)">
                  {{ selected.includes(item.id) ? 'In basket · Remove' : 'Add to basket' }}
                </button>
              </article>
            </div>
          </section>

          <section v-for="section in otherSections" :key="section.name" class="st-card" :aria-label="section.name">
            <div class="st-head"><h2>{{ section.name }}</h2></div>
            <div class="st-grid">
              <article v-for="item in section.items" :key="item.id" class="st-gem" :class="{ on: selected.includes(item.id) }">
                <img v-if="secureUrl(item.image)" :src="secureUrl(item.image)" :alt="item.name" loading="lazy" class="st-gemicon st-img" />
                <div class="st-grow">
                  <h3>{{ item.name }}</h3>
                  <div class="st-gprice">{{ money(item.total_price, item.currency) }}</div>
                  <p v-if="item.type === 'subscription' || item.type === 'both'" class="st-muted st-small">{{ item.type === 'subscription' ? 'Recurring payment.' : 'Subscription option available.' }} Review the billing terms at checkout.</p>
                </div>
                <button type="button" class="st-btn st-full" :class="{ primary: !selected.includes(item.id), active: selected.includes(item.id) }" :disabled="lock" :aria-pressed="selected.includes(item.id)" @click="toggle(item)">
                  {{ selected.includes(item.id) ? 'In basket · Remove' : 'Add to basket' }}
                </button>
              </article>
            </div>
          </section>

          <section v-if="showCompare" class="st-card" aria-labelledby="cmp-h">
            <div class="st-head">
              <h2 id="cmp-h">Compare ranks</h2>
              <span class="st-muted">Every tier keeps everything from the tiers below.</span>
            </div>
            <div class="st-scroll">
              <table class="st-cmp">
                <thead>
                  <tr>
                    <th scope="col">Perk</th>
                    <th v-for="item in rankItems" :key="item.id" scope="col">{{ item.name }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr>
                    <th scope="row">Price</th>
                    <td v-for="item in rankItems" :key="item.id"><strong>{{ money(item.total_price, item.currency) }}</strong></td>
                  </tr>
                  <tr v-for="[label, values] in COMPARE" :key="label">
                    <th scope="row">{{ label }}</th>
                    <td v-for="(value, index) in values" :key="index">
                      <svg v-if="value === true" role="img" aria-label="Included" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3" class="st-yes"><path d="m5 12 5 5 9-10" /></svg>
                      <span v-else-if="value === false" role="img" aria-label="Not included" class="st-no">—</span>
                      <template v-else>{{ value }}</template>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>

          <a href="#basket" class="st-mbar">
            <span class="st-grow">{{ countText }} · {{ money(total, currency, false) }}</span>
            <span class="st-mbtn">View basket</span>
          </a>
        </div>

        <aside id="basket" class="st-card st-aside" aria-labelledby="basket-h">
          <form @submit.prevent="prepare">
            <div class="st-head"><h2>Your Minecraft account</h2></div>
            <div class="st-body">
              <label for="mc-name">Minecraft Java username</label>
              <input id="mc-name" v-model.trim="username" name="username" autocomplete="off" autocapitalize="none" :spellcheck="false" maxlength="16" placeholder="e.g. Steve" required :readonly="lock" :aria-invalid="nameError" aria-describedby="name-help" :class="{ bad: nameError }" @input="editBasket" />
              <p v-if="nameError" class="st-bad-text">3–16 characters: letters, numbers and underscores only.</p>
              <div id="name-help" class="st-warn">
                <strong>Check the spelling</strong>
                <div>Purchases are delivered to this exact account and can't be moved later.</div>
              </div>
            </div>

            <div class="st-head st-head-line">
              <h2 id="basket-h">Basket</h2>
              <span class="st-badge">{{ countText }}</span>
            </div>
            <div class="st-body">
              <div v-if="!cart.length" class="st-empty">Your basket is empty. Add a rank or gems to get started.</div>
              <template v-else>
                <ul class="st-lines">
                  <li v-for="item in cart" :key="item.id">
                    <span class="st-grow"><strong>{{ item.name }}</strong><span class="st-muted st-small">{{ categoryName(item) === 'Ranks' ? 'Rank' : categoryName(item) }}</span></span>
                    <span class="st-num">{{ money(item.total_price, item.currency) }}</span>
                    <button type="button" class="st-icon" :disabled="lock" :aria-label="`Remove ${item.name}`" @click="toggle(item)">
                      <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><path d="M6 6l12 12M18 6 6 18" /></svg>
                    </button>
                  </li>
                </ul>
                <div class="st-total"><span class="st-muted">Total</span><span><strong>{{ money(total, currency, false) }}</strong> <small class="st-muted">{{ currency }}</small></span></div>
              </template>

              <div aria-live="polite" class="st-actions">
                <template v-if="!basket">
                  <button type="submit" class="st-btn primary st-full st-tall" :disabled="busy || !cart.length || !validName">
                    <svg v-if="busy" class="st-spin" aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6"><path d="M21 12a9 9 0 1 1-9-9" /></svg>
                    {{ busy ? 'Preparing checkout…' : 'Review checkout' }}
                  </button>
                  <p v-if="cart.length && !validName" class="st-muted st-small st-center">Enter your Minecraft username above to continue.</p>
                </template>
                <div v-else class="st-ready">
                  <strong>Ready to pay</strong>
                  <div class="st-muted st-small">{{ money(basket.total_price, basket.currency, false) }} {{ basket.currency }} for <strong class="st-text">{{ basket.username || username }}</strong>. Final taxes, discounts and any recurring terms are shown at checkout.</div>
                  <p v-if="busy" role="status" class="st-small">Loading secure checkout…</p>
                  <button v-else-if="checkoutReady" type="button" class="st-btn primary st-full st-tall" @click="launch">Continue to payment</button>
                  <div class="st-links">
                    <a v-if="checkoutUrl" :href="checkoutUrl" target="_blank" rel="noopener noreferrer">Open checkout in a new tab ↗</a>
                    <button type="button" class="st-link" @click="editBasket">Edit basket</button>
                  </div>
                </div>
              </div>
              <div class="st-muted st-small st-center st-secure">
                <svg aria-hidden="true" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><rect x="4" y="11" width="16" height="10" rx="2" /><path d="M8 11V7a4 4 0 0 1 8 0v4" /></svg>
                Payments are handled by Tebex
              </div>
            </div>
          </form>
        </aside>
      </div>
      <p class="st-muted st-small st-center">For support or a purchase history, please send us a ticket in <a href="https://discord.aechronis.net/">our Discord</a>.</p>
    </template>
  </div>
</template>

<style scoped>
.st {
  --bg: var(--vp-c-bg); --soft: var(--vp-c-bg-soft); --line: var(--vp-c-divider);
  --text: var(--vp-c-text-1); --text2: var(--vp-c-text-2);
  --brand: var(--vp-c-brand-1); --btn: var(--vp-c-brand-3); --bsoft: var(--vp-c-brand-soft); --def: var(--vp-c-default-soft);
  --warn: var(--vp-c-warning-1); --wsoft: var(--vp-c-warning-soft); --ok: var(--vp-c-success-1); --oksoft: var(--vp-c-success-soft); --bad: var(--vp-c-danger-1);
  container-type: inline-size; display: flex; flex-direction: column; gap: 16px;
  max-width: 1600px; margin: 0 auto; padding: 24px 32px 48px; box-sizing: border-box; color: var(--text); line-height: 1.5;
}
.st h1 { margin: 0; font-size: 26px; font-weight: 700; letter-spacing: -.02em; line-height: 1; }
.st h2, .st h3 { margin: 0; border: 0; padding: 0; letter-spacing: 0; }
.st p { margin: 0; }
.st ul { margin: 0; padding: 0; list-style: none; }
.st a { color: var(--brand); font-weight: 500; text-decoration: none; }
.st a:hover { text-decoration: underline; }
.st button, .st input { font: inherit; color: inherit; }
.st button { cursor: pointer; }
.st button:disabled { cursor: not-allowed; }
.st button:focus-visible, .st a:focus-visible, .st input:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; }
.st-muted { color: var(--text2); }
.st-small { font-size: 12px; }
.st-center { text-align: center; }
.st-grow { flex: 1; min-width: 0; }
.st-text { color: var(--text); }
.st-num { font-variant-numeric: tabular-nums; font-weight: 500; }
.st-note { display: flex; gap: 12px; align-items: flex-start; padding: 12px 16px; border-radius: 8px; background: var(--soft); }
.st-ok { background: var(--oksoft); }
.st-ok > svg { color: var(--ok); flex: none; margin-top: 1px; }
.st-bad { border: 1px solid var(--bad); }

.st-layout { display: flex; flex-wrap: wrap; gap: 16px; align-items: flex-start; }
.st-main { flex: 999 1 560px; min-width: 0; display: flex; flex-direction: column; gap: 16px; }
.st-aside { flex: 1 1 360px; position: sticky; top: 80px; }
.st-card { background: var(--soft); border: 1px solid var(--line); border-radius: 12px; min-width: 0; }
.st-head { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 4px 12px; padding: 12px 16px; border-bottom: 1px solid var(--line); }
.st-head h2 { font-size: 16px; font-weight: 700; line-height: 1.3; }
.st-head .st-muted { font-size: 13px; }
.st-head-line { border-top: 1px solid var(--line); align-items: center; }
.st-head code, .st code { font-size: 12px; background: var(--def); padding: 1px 6px; border-radius: 4px; color: var(--text); }
.st-body { padding: 16px; display: flex; flex-direction: column; gap: 10px; }
.st-badge { font-size: 11px; font-weight: 600; padding: 1px 8px; border-radius: 999px; white-space: nowrap; background: var(--def); color: var(--text2); }
.st-badge.solid, .st-flag { background: var(--btn); color: var(--vp-c-white); }
.st-badge.okb { background: var(--oksoft); color: var(--ok); }

.st-ranks { padding: 28px 20px 20px; display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 28px 16px; }
.st-pkg { position: relative; display: flex; flex-direction: column; padding: 18px 14px 14px; border-radius: 10px; background: var(--bg); border: 1px solid var(--line); }
.st-pkg.feat, .st-pkg.on, .st-gem.on { border: 2px solid var(--brand); }
.st-pkg.on, .st-gem.on { background: var(--bsoft); }
.st-pkg.feat:not(.on) { padding: 18px 14px 14px; }
.st-flag { position: absolute; top: -11px; left: 12px; line-height: 20px; padding: 0 10px; }
.st-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.st-row h3 { font-size: 19px; font-weight: 700; }
.st-tier { font-size: 11px; font-weight: 600; color: var(--text2); }
.st-crowns { height: 76px; margin-top: 10px; border-radius: 8px; background: var(--def); display: flex; align-items: center; justify-content: center; gap: 6px; color: var(--text2); }
.st-price { margin-top: 10px; min-height: 36px; font-size: 32px; font-weight: 700; letter-spacing: -.02em; font-variant-numeric: tabular-nums; }
.st-plus { display: flex; align-items: center; gap: 8px; margin: 12px 0 10px; padding: 8px 12px; border-radius: 8px; background: var(--bsoft); color: var(--brand); font-weight: 700; line-height: 1.3; }
.st-plus svg { flex: none; }
.st-plus-gap { height: 36px; margin: 12px 0 10px; }
.st-perks { display: flex; flex-direction: column; gap: 6px; line-height: 1.45; flex: 1; }
.st-perks li { display: flex; gap: 8px; }
.st-perks svg { flex: none; margin-top: 4px; color: var(--ok); }

.st-grid { padding: 16px; display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 12px; }
.st-gem { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; padding: 16px 14px 14px; border-radius: 10px; background: var(--bg); border: 1px solid var(--line); }
.st-gemicon { width: 52px; height: 52px; flex: none; border-radius: 8px; background: var(--def); display: grid; place-items: center; color: var(--text2); }
.st-img { object-fit: contain; }
.st-gem h3 { font-size: 14px; font-weight: 700; }
.st-title { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 6px; }
.st-gprice { font-size: 20px; font-weight: 700; font-variant-numeric: tabular-nums; }

.st-btn { margin-top: 14px; height: 40px; padding: 0 16px; border-radius: 20px; font-size: 14px; font-weight: 600; border: 1px solid var(--line); background: transparent; display: flex; align-items: center; justify-content: center; gap: 8px; }
.st-btn:hover:not(:disabled) { border-color: var(--brand); }
.st-btn.primary { background: var(--btn); border-color: var(--btn); color: var(--vp-c-white); }
.st-btn.active { background: var(--bsoft); border-color: var(--brand); color: var(--brand); }
.st-btn:disabled { opacity: .55; }
.st-full { flex: 1 0 100%; margin-top: 0; }
.st-pkg .st-btn { margin-top: 14px; }
.st-tall { height: 44px; border-radius: 22px; }
.st-icon { flex: none; width: 32px; height: 32px; border: 0; border-radius: 8px; background: transparent; color: var(--text2); display: grid; place-items: center; }
.st-link { border: 0; padding: 0; background: transparent; color: var(--text2); font-weight: 500; }

.st-scroll { overflow-x: auto; }
.st-cmp { width: 100%; min-width: 620px; border-collapse: separate; border-spacing: 0; font-size: 14px; margin: 0; display: table; }
.st-cmp th, .st-cmp td { padding: 10px 14px; border: 0; border-bottom: 1px solid var(--line); background: transparent; text-align: center; vertical-align: middle; font-variant-numeric: tabular-nums; }
.st-cmp thead th { font-size: 15px; font-weight: 700; }
.st-cmp thead th:first-child, .st-cmp th[scope=row] { text-align: left; }
.st-cmp th[scope=row] { font-weight: 500; color: var(--text2); }
.st-cmp tbody tr:last-child th, .st-cmp tbody tr:last-child td { border-bottom: 0; }
.st-cmp tr { background: transparent; border: 0; }
.st-yes { color: var(--ok); display: block; margin: 0 auto; }
.st-no { color: var(--vp-c-text-3); }

.st-mbar { display: none; position: sticky; bottom: 12px; align-items: center; gap: 12px; padding: 0 8px 0 18px; height: 52px; border-radius: 26px; background: var(--btn); color: var(--vp-c-white) !important; font-weight: 600; box-shadow: 0 8px 24px rgba(0, 0, 0, .28); }
.st-mbar:hover { text-decoration: none !important; }
.st-mbtn { padding: 0 14px; height: 36px; display: flex; align-items: center; border-radius: 18px; background: rgba(255, 255, 255, .18); }

.st label { display: block; font-size: 13px; font-weight: 600; margin-bottom: -4px; }
.st input { display: block; width: 100%; box-sizing: border-box; height: 44px; padding: 0 12px; border-radius: 10px; background: var(--bg); border: 1px solid var(--line); font-size: 15px; }
.st input:focus { border-color: var(--brand); }
.st input.bad { border-color: var(--bad); }
.st-bad-text { font-size: 13px; color: var(--bad); }
.st-warn { padding: 10px 14px; border-radius: 8px; background: var(--wsoft); font-size: 13px; line-height: 1.5; }
.st-warn strong { color: var(--warn); }
.st-empty { padding: 20px 12px; border: 1px dashed var(--line); border-radius: 10px; text-align: center; color: var(--text2); font-size: 13px; }
.st-lines li { display: flex; align-items: center; gap: 8px; padding: 8px 0; border-bottom: 1px solid var(--line); }
.st-lines strong, .st-lines .st-muted { display: block; }
.st-total { display: flex; justify-content: space-between; align-items: baseline; }
.st-total strong { font-size: 22px; font-variant-numeric: tabular-nums; }
.st-actions { display: flex; flex-direction: column; gap: 6px; margin-top: 4px; }
.st-ready { display: flex; flex-direction: column; gap: 8px; padding: 12px 14px; border-radius: 8px; background: var(--bsoft); }
.st-ready .st-btn { margin-top: 2px; }
.st-links { display: flex; justify-content: space-between; flex-wrap: wrap; gap: 4px 12px; font-size: 13px; }
.st-secure { display: flex; gap: 6px; align-items: center; justify-content: center; }
.st-spin { animation: st-spin .8s linear infinite; }
@keyframes st-spin { to { transform: rotate(360deg); } }

@container (max-width: 759px) {
  .st-mbar { display: flex; }
  .st-ranks { grid-template-columns: minmax(0, 1fr); }
  .st-aside { position: static; }
}
@media (max-width: 640px) { .st { padding: 16px; } }
</style>

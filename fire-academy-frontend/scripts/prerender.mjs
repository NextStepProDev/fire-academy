// Head-only prerendering for static/listing routes.
//
// Why: the app is a client-side SPA, so nginx serves the same generic index.html
// for every static route. To bots (incl. Googlebot) every URL looks byte-identical
// with the same <title> and no <link rel="canonical"> -> "Duplicate without
// user-selected canonical" in Search Console. Detail pages (/kadra/<id>,
// /{cat}/rodzaj|termin/<id>) are already handled for bots by the backend OgController
// via nginx rewrites; only the static/listing routes lack per-page <head>.
//
// This runs after `vite build`. It clones dist/index.html for each static route and
// rewrites <title>, <meta name="description">, og:title/og:description, and injects
// <link rel="canonical"> + <meta property="og:url">. Body stays SPA-rendered.
//
// ⚠️ dist/index.html itself is NOT rewritten and must never carry a canonical. nginx serves it
// for every path without a file of its own (instructor pages, event pages, login, unknown paths).
// This script once wrote the home page's head into it, so every one of those pages declared the
// home page as its canonical before React added the right one: two contradicting canonicals. The
// home page now lives in dist/prerender/index.html, served by `location = /` in nginx.conf.
//
// ⚠️ Tags the app sets again carry data-prerendered, and main.tsx removes them before the first
// render. react-helmet-async on React 19 renders native tags and adopts nothing already in <head>,
// so without that every page ends up with two canonicals and two descriptions.
//
// Meta mirrors what <Seo> (src/components/seo/Seo.tsx) sets on each page so the raw
// HTML matches the post-hydration DOM (no title flicker / mismatch). Listing titles +
// descriptions mirror EventsPage.seoTitleMap / descriptionMap (SEO copy, not the visible
// <h1>); the home title mirrors HomePage's <Seo title>.
//
// Single language (pl) -> no hreflang. Resilient: any failure logs a warning and
// keeps the SPA fallback (exit code stays 0 so the build never breaks).

import { readFileSync, writeFileSync, mkdirSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const SITE_NAME = 'Fire Academy'
export const BASE_URL = 'https://fireworkout.pl'
// Mirrors HomePage's <Seo title> (brand suffix appended below) + Seo.tsx DEFAULT_DESCRIPTION.
const HOME_TITLE = 'Szkoła sztuk walki Katowice — MMA, kickboxing, boks'
const DEFAULT_DESCRIPTION =
  'Szkoła sztuk walki w Katowicach — MMA, kickboxing, boks, zapasy i przygotowanie motoryczne. Trening personalny w małych grupach, realne efekty.'

const here = dirname(fileURLToPath(import.meta.url))
const root = resolve(here, '..')

// Titles + descriptions mirror src/pages/EventsPage.tsx seoTitleMap / descriptionMap
// and HomePage's <Seo> — keep in sync.
export const ROUTES = [
  { path: '/', title: HOME_TITLE, description: DEFAULT_DESCRIPTION },
  { path: '/treningi', title: 'Treningi sztuk walki i przygotowanie motoryczne Katowice', description: 'Treningi sztuk walki w Katowicach — MMA, kickboxing, boks, zapasy. Personalne i małe grupy (4–6 osób), indywidualne podejście i realne efekty.' },
  { path: '/obozy', title: 'Obozy sportowe sztuk walki — Katowice i okolice', description: 'Obozy sportowe ze sztuk walki i przygotowania motorycznego z Fire Academy. Sprawdź terminy, programy i dostępne miejsca.' },
  { path: '/szkolenia', title: 'Szkolenia i kursy trenerskie sztuk walki', description: 'Szkolenia i kursy trenerskie ze sztuk walki i przygotowania motorycznego. Podnieś kwalifikacje z doświadczoną kadrą Fire Academy.' },
  { path: '/polityka-prywatnosci', title: 'Polityka prywatności', description: 'Polityka prywatności Fire Academy — jakie dane zbieramy, w jakim celu, jak długo je przechowujemy i jakie prawa Ci przysługują.' },
]

function escapeAttr(s) {
  return String(s)
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
}

function escapeText(s) {
  return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

/**
 * Where the route is written, relative to dist/. Flat <path>.html so nginx serves /treningi from
 * /treningi.html with no trailing-slash redirect; the home page goes to prerender/, never to the
 * index.html fallback.
 */
export function outputPath(path) {
  return path === '/' ? 'prerender/index.html' : `${path.replace(/^\//, '')}.html`
}

/** The template with the route's head. */
export function renderRoute(template, { path, title, description }) {
  // Matches Seo.tsx: SITE_NAME stays as-is, otherwise "Title | Fire Academy".
  const fullTitle = title === SITE_NAME ? SITE_NAME : `${title} | ${SITE_NAME}`
  const url = `${BASE_URL}${path}`

  let html = template
  html = html.replace(/<title>[\s\S]*?<\/title>/, `<title>${escapeText(fullTitle)}</title>`)
  html = html.replace(
    /<meta data-prerendered name="description" content="[^"]*"\s*\/?>/,
    `<meta data-prerendered name="description" content="${escapeAttr(description)}" />`,
  )
  html = html.replace(
    /<meta data-prerendered property="og:title" content="[^"]*"\s*\/?>/,
    `<meta data-prerendered property="og:title" content="${escapeAttr(fullTitle)}" />`,
  )
  html = html.replace(
    /<meta data-prerendered property="og:description" content="[^"]*"\s*\/?>/,
    `<meta data-prerendered property="og:description" content="${escapeAttr(description)}" />`,
  )

  // canonical + og:url (the template has neither) injected before </head>.
  const inject =
    `    <link data-prerendered rel="canonical" href="${escapeAttr(url)}" />\n` +
    `    <meta data-prerendered property="og:url" content="${escapeAttr(url)}" />\n`
  return html.replace('</head>', `${inject}  </head>`)
}

function main() {
  try {
    const template = readFileSync(join(root, 'dist', 'index.html'), 'utf-8')
    let written = 0
    for (const route of ROUTES) {
      const outFile = join(root, 'dist', outputPath(route.path))
      mkdirSync(dirname(outFile), { recursive: true })
      writeFileSync(outFile, renderRoute(template, route), 'utf-8')
      written++
    }
    console.log(`[prerender] generated ${written} static route page(s)`)
  } catch (err) {
    console.warn(`[prerender] skipped (SPA fallback kept): ${err?.message ?? err}`)
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main()
}

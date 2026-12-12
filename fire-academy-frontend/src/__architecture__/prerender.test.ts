import { describe, it, expect } from 'vitest'
import { BASE_URL, ROUTES, outputPath, renderRoute } from '../../scripts/prerender.mjs'

/**
 * index.html is the file nginx serves for every path without a prerendered file of its own:
 * instructor and event pages, login, unknown paths. The prerender once wrote the home page's
 * canonical into it, so every one of those pages declared itself a copy of the home page in its raw
 * HTML, next to the right canonical React added later. Nothing on screen shows it; Search Console
 * only reports the pages it then refuses to index.
 *
 * Read through import.meta.glob rather than node:fs, which this package has no types for.
 */
const raw = import.meta.glob(['/index.html', '/nginx.conf'], { query: '?raw', import: 'default', eager: true }) as Record<string, string>
const INDEX_HTML = raw['/index.html']
const NGINX = raw['/nginx.conf']

function tags(html: string, pattern: RegExp): string[] {
  return html.match(pattern) ?? []
}

describe('prerendered heads', () => {
  it('should keep the fallback index.html free of anything that names a URL', () => {
    const markup = INDEX_HTML.replace(/<!--[\s\S]*?-->/g, '')
    expect(markup).not.toMatch(/rel="canonical"/)
    expect(markup).not.toMatch(/og:url/)
  })

  it('should never write a route over the index.html fallback', () => {
    for (const route of ROUTES) {
      expect(outputPath(route.path)).not.toBe('index.html')
    }
  })

  it('should serve the home page from the file the prerender writes', () => {
    expect(outputPath('/')).toBe('prerender/index.html')
    expect(NGINX).toMatch(/location = \/ \{[^}]*try_files \/prerender\/index\.html \/index\.html;/)
    expect(NGINX).toMatch(/location \/prerender\/ \{\s*internal;\s*\}/)
  })

  it.each(ROUTES.map(r => [r.path, r] as const))('should render one removable canonical and its own head for %s', (_path, route) => {
    const html = renderRoute(INDEX_HTML, route)
    const url = `${BASE_URL}${route.path}`

    // Attribute names are matched after whitespace: a lost space glues the marker onto the next
    // attribute (data-prerenderedrel="canonical"), which a browser reads as no rel at all.
    const canonicals = tags(html, /<link\s[^>]*\srel="canonical"[^>]*>/g)
    expect(canonicals).toHaveLength(1)
    expect(canonicals[0]).toContain(` href="${url}"`)
    // Without the marker main.tsx leaves these in place and <Seo> adds its own copy next to them.
    for (const tag of [...canonicals, ...tags(html, /<meta\s[^>]*\s(name="description"|property="og:[a-z_]+")[^>]*>/g)]) {
      expect(tag).toMatch(/^<(link|meta) data-prerendered\s/)
    }
    // Each replacement matches the template by exact markup, so a reordered attribute in
    // index.html silently leaves the home page's text in place; every replaced tag is checked.
    const attr = (s: string) => s.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    const fullTitle = `${route.title} | Fire Academy`
    expect(html).toContain(`<meta data-prerendered name="description" content="${attr(route.description)}" />`)
    expect(html).toContain(`<meta data-prerendered property="og:title" content="${attr(fullTitle)}" />`)
    expect(html).toContain(`<meta data-prerendered property="og:description" content="${attr(route.description)}" />`)
    expect(html).toContain(`<meta data-prerendered property="og:url" content="${url}" />`)
    expect(tags(html, /\sname="description"/g)).toHaveLength(1)
    expect(tags(html, /\sproperty="og:(title|description|url)"/g)).toHaveLength(3)
  })
})

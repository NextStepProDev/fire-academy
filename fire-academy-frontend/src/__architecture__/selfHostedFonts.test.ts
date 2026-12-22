import { describe, expect, it } from 'vitest'

const files = import.meta.glob<string>(['/index.html', '/src/main.tsx'], {
  query: '?raw',
  import: 'default',
  eager: true,
})

/**
 * nginx.conf sends `style-src 'self'; font-src 'self'`, so a font linked from Google never loads:
 * the site ran on the system font from May to December 2026 and nothing failed.
 * CSS is not checked here: Vitest hands a stylesheet back as an empty module.
 */
describe('fonts come from our own origin', () => {
  it('index.html loads nothing from another host', () => {
    expect(files['/index.html']).not.toMatch(/<(link|script)[^>]+(href|src)="https?:/)
  })

  it('the font is bundled', () => {
    expect(files['/src/main.tsx']).toContain("import '@fontsource-variable/montserrat/wght.css'")
  })
})

import { describe, it, expect } from 'vitest'

/**
 * Every `<label>` names a form field: either through `htmlFor` or by wrapping the field itself.
 *
 * A label sitting next to its input without `htmlFor` looks right on screen, which is why it goes
 * unnoticed. To a screen reader the field has no name at all ("edit text, blank"), and clicking the
 * label does not focus the field. The admin "send email" dialog shipped like that. Text that only
 * heads a group of controls (each with its own name) is not a label: use a `<span>` or `<p>`.
 *
 * Sources are read through `import.meta.glob` rather than `node:fs` so the gate needs no
 * `@types/node` in a frontend package that otherwise has no use for it.
 */

const sources = import.meta.glob('../**/*.tsx', {
  eager: true,
  query: '?raw',
  import: 'default',
}) as Record<string, string>

/** Strips comments so commentary about labels never trips the gate. */
function stripComments(source: string): string {
  return source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '')
}

/** A wrapped field: a native control, or a component (capitalised tag) that renders one. */
const WRAPS_A_FIELD = /<(input|select|textarea|[A-Z])/

export function unlinkedLabels(source: string): string[] {
  const found: string[] = []
  for (const match of stripComments(source).matchAll(/<label\b([^>]*)>([\s\S]*?)<\/label>/g)) {
    const [whole, attributes, content] = match
    if (/\bhtmlFor=/.test(attributes) || WRAPS_A_FIELD.test(content)) continue
    found.push(whole.replace(/\s+/g, ' ').slice(0, 120))
  }
  return found
}

describe('form labels', () => {
  it('ties every label to its field', () => {
    const offenders = Object.entries(sources)
      .filter(([path]) => !path.endsWith('.test.tsx'))
      .flatMap(([path, source]) => unlinkedLabels(source).map(label => `${path}: ${label}`))

    expect(
      offenders,
      `A <label> without htmlFor that does not wrap its field leaves the field unnamed for screen ` +
        `readers. Add htmlFor + id, wrap the field, or use a <span> for a heading over several controls.\n` +
        offenders.join('\n'),
    ).toEqual([])
  })

  it('recognises the shapes it is meant to catch and allow', () => {
    expect(unlinkedLabels('<label className="x">{t("a")}</label><input />')).toHaveLength(1)
    expect(unlinkedLabels('<label htmlFor="a">{t("a")}</label><input id="a" />')).toEqual([])
    expect(unlinkedLabels('<label className="x"><input type="checkbox" /> {t("a")}</label>')).toEqual([])
    expect(unlinkedLabels('<label>\n  <Checkbox />\n</label>')).toEqual([])
  })

  it('sees the files it is meant to guard', () => {
    // A glob that silently matches nothing would make the gate above pass forever.
    expect(Object.keys(sources).length).toBeGreaterThan(20)
  })
})

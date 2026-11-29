import { describe, it, expect } from 'vitest'

/**
 * `TimeScrollPicker` is how a time of day is picked; a raw `<input type="time">` is not allowed.
 *
 * On a computer the native field is a bare text box with nothing to pick from with the mouse:
 * Safari on macOS has no picker at all, Chrome hides one behind a small clock icon. The coach plans
 * at a desk, so that was the main way the training form was used. Nothing about the native field
 * looks wrong at the call site, hence a gate rather than vigilance — the same reasoning as
 * `dateInput.test.ts`. Sources are read through `import.meta.glob` for the same reason too.
 */

const OWNER = '../components/ui/TimeScrollPicker.tsx'

const sources = import.meta.glob('../**/*.tsx', {
  eager: true,
  query: '?raw',
  import: 'default',
}) as Record<string, string>

/** Strips comments so commentary about time inputs never trips the gate. */
function stripComments(source: string): string {
  return source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '')
}

describe('time fields', () => {
  it('routes every time of day through TimeScrollPicker', () => {
    const offenders = Object.entries(sources)
      .filter(([path]) => !path.endsWith('.test.tsx'))
      .filter(([, source]) => /type=["']time["']/.test(stripComments(source)))
      .map(([path]) => path)

    expect(
      offenders,
      `A bare <input type="time"> gives a mouse nothing to pick from on a computer (Safari shows ` +
        `no picker at all). Use <TimeScrollPicker> from components/ui/TimeScrollPicker.\n` +
        offenders.join('\n'),
    ).toEqual([])
  })

  it('sees the files it is meant to guard', () => {
    // A glob that silently matches nothing would make the gate above pass forever.
    expect(Object.keys(sources).length).toBeGreaterThan(20)
    expect(sources[OWNER]).toBeDefined()
  })
})

import { describe, it, expect, vi } from 'vitest'
import { useState } from 'react'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { OptionalTimeField } from './OptionalTimeField'

vi.mock('react-i18next', async (importOriginal) => ({
  ...(await importOriginal<typeof import('react-i18next')>()),
  useTranslation: () => ({ t: (key: string) => key, i18n: { language: 'pl' } }),
}))

function Field({ initial = '', required = false, onChange = vi.fn() }: {
  initial?: string; required?: boolean; onChange?: (v: string) => void
}) {
  const [value, setValue] = useState(initial)
  return (
    <OptionalTimeField label="Do" value={value} initialValue="18:00" required={required}
      onChange={v => { setValue(v); onChange(v) }} />
  )
}

describe('OptionalTimeField', () => {
  // A wheel always shows some hour, so "no end time" has to be a state of its own.
  it('stays empty until a time is asked for, then starts at the initial value', async () => {
    const onChange = vi.fn()
    const user = userEvent.setup()
    render(<Field onChange={onChange} />)

    expect(screen.queryByRole('spinbutton')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Do: timePicker.set' }))

    expect(onChange).toHaveBeenLastCalledWith('18:00')
    expect(screen.getByRole('spinbutton', { name: 'Do: timePicker.hour' })).toHaveAttribute('aria-valuenow', '18')
  })

  it('can be emptied again, which is how an optional end is removed', async () => {
    const onChange = vi.fn()
    const user = userEvent.setup()
    render(<Field initial="19:30:00" onChange={onChange} />)

    await user.click(screen.getByRole('button', { name: 'Do: timePicker.clear' }))

    expect(onChange).toHaveBeenLastCalledWith('')
    expect(screen.getByRole('button', { name: 'Do: timePicker.set' })).toBeInTheDocument()
  })

  // The button that was clicked unmounts; without this a keyboard user is dropped on <body> and has
  // to Tab from the top of the page back to the form.
  it('keeps the keyboard in the field when a time is set or emptied', async () => {
    const user = userEvent.setup()
    render(<Field />)

    await user.click(screen.getByRole('button', { name: 'Do: timePicker.set' }))
    expect(screen.getByRole('spinbutton', { name: 'Do: timePicker.hour' })).toHaveFocus()

    await user.click(screen.getByRole('button', { name: 'Do: timePicker.clear' }))
    expect(screen.getByRole('button', { name: 'Do: timePicker.set' })).toHaveFocus()
  })

  it('offers no way to empty a required time once set', () => {
    render(<Field initial="17:00" required />)

    expect(screen.queryByRole('button', { name: 'Do: timePicker.clear' })).not.toBeInTheDocument()
  })
})

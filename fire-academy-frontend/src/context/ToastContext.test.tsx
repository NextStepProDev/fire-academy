import { describe, it, expect } from 'vitest'
import { render, screen, act } from '@testing-library/react'
import { ToastProvider, useToast } from './ToastContext'

/* The value was a fresh object on every render of the provider, and the provider re-renders on
   every toast shown and dismissed — so every useToast caller re-rendered with it. */
describe('ToastProvider value', () => {
  it('does not re-render a caller when a toast appears', () => {
    let renders = 0
    function Caller() {
      renders += 1
      const { showToast } = useToast()
      return <button onClick={() => showToast('Zapisano')}>show</button>
    }
    render(
      <ToastProvider>
        <Caller />
      </ToastProvider>,
    )
    const before = renders

    act(() => screen.getByText('show').click())

    expect(screen.getByText('Zapisano')).toBeInTheDocument()
    expect(renders).toBe(before)
  })
})

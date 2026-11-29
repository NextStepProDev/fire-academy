import { useEffect, useRef } from 'react'
import { useTranslation } from 'react-i18next'
import clsx from 'clsx'
import { Clock, X } from 'lucide-react'
import { TimeScrollPicker } from './TimeScrollPicker'

interface OptionalTimeFieldProps {
  label: string
  /** "HH:mm" (seconds from the API are ignored), or '' for "no time". */
  value: string
  onChange: (value: string) => void
  /** Where the wheels start when a time is first set. */
  initialValue: string
  /** Paints the empty state as an error, for a time the form requires (a slot's start). */
  invalid?: boolean
  /** Set for a required time: once there, it can be changed but not removed. */
  required?: boolean
  labelClassName?: string
}

/**
 * A time of day that may be left empty, for the admin forms.
 * <p>
 * A wheel always shows some hour, so it cannot say "no time" on its own. Events and slots have an
 * optional end (and an event an optional start), and those used to be an empty native field. Empty
 * here is a button that reveals the wheels; set, the wheels come with a button that empties them again.
 */
export function OptionalTimeField({
  label, value, onChange, initialValue, invalid = false, required = false,
  labelClassName = 'block text-sm font-medium text-surface-300 mb-1',
}: OptionalTimeFieldProps) {
  const { t } = useTranslation('common')
  const rootRef = useRef<HTMLDivElement>(null)
  // The clicked button unmounts as the field switches state, which drops keyboard focus on <body>.
  // Only after a click here: a value arriving from outside (opening a form) must not steal focus.
  const moveFocusRef = useRef(false)
  const isSet = Boolean(value)

  useEffect(() => {
    if (!moveFocusRef.current) return
    moveFocusRef.current = false
    rootRef.current?.querySelector<HTMLElement>(isSet ? '[role="spinbutton"]' : 'button')?.focus()
  }, [isSet])

  const change = (next: string) => {
    moveFocusRef.current = true
    onChange(next)
  }

  if (!isSet) {
    return (
      <div ref={rootRef}>
        <span className={labelClassName}>{label}</span>
        <button
          type="button"
          onClick={() => change(initialValue)}
          aria-label={`${label}: ${t('timePicker.set')}`}
          className={clsx(
            'flex w-full items-center justify-center gap-2 rounded-lg border bg-surface-800 px-3 py-2 text-sm text-surface-300 transition-colors hover:border-primary-500 hover:text-surface-100 focus:outline-none focus-visible:ring-2 focus-visible:ring-primary-500',
            invalid ? 'border-rose-500' : 'border-surface-700',
          )}
        >
          <Clock className="h-4 w-4" />
          {t('timePicker.set')}
        </button>
      </div>
    )
  }

  return (
    <div ref={rootRef} className="flex items-end gap-1">
      <TimeScrollPicker label={label} value={value} onChange={onChange} labelClassName={labelClassName} />
      {!required && (
        <button
          type="button"
          onClick={() => change('')}
          aria-label={`${label}: ${t('timePicker.clear')}`}
          className="mb-1 rounded p-1 text-surface-400 transition-colors hover:bg-surface-700 hover:text-rose-400 focus:outline-none focus-visible:ring-2 focus-visible:ring-primary-500"
        >
          <X className="h-4 w-4" />
        </button>
      )}
    </div>
  )
}

import { useEffect, useLayoutEffect, useRef, useState, type ChangeEvent, type FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import clsx from 'clsx'
import { ImagePlus, Send, X } from 'lucide-react'
import { Button } from '../ui/Button'
import { LoadingSpinner } from '../ui/LoadingSpinner'
import { CommentPhoto } from './CommentPhoto'
import { compressImage, isHeic, PHOTO_ACCEPT, PHOTO_TYPES, TRAINING_PHOTO_COMPRESSION, validateImageFile } from '../../utils/imageUtils'
import type { TrainingCalendarAdapter } from './adapter'
import { SHORT_STALE_MS } from '../../utils/queryFreshness'

/** Two people ever, so bubbles left/right carry the whole "who said this" story. */
export function CommentThread({ trainingId, adapter }: { trainingId: string; adapter: TrainingCalendarAdapter }) {
  const { t } = useTranslation('calendar')
  const queryClient = useQueryClient()
  const [body, setBody] = useState('')
  const [photo, setPhoto] = useState<File | null>(null)
  const [photoPreview, setPhotoPreview] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const addPhotoButtonRef = useRef<HTMLButtonElement>(null)
  // The remove button unmounts together with the preview, which drops keyboard focus on <body>.
  // Set only by that button: a send also clears the photo and must leave focus where it is.
  const refocusAddPhotoRef = useRef(false)
  const listRef = useRef<HTMLUListElement>(null)
  // Whether the next change to the list should land on the newest message. True on open (a chat
  // reads from the bottom), true after my own send (otherwise the new bubble lands below the fold
  // and looks unsent), and otherwise it follows the reader: someone scrolled up to an older message
  // is not yanked down by a background refetch bringing in the other side's reply.
  const stickToBottomRef = useRef(true)

  const commentsQuery = useQuery({
    queryKey: ['training-comments', trainingId],
    queryFn: () => adapter.getComments(trainingId),
    staleTime: SHORT_STALE_MS,
  })

  // Layout effect, not a plain one: the jump happens before paint, so the thread never flashes at
  // the top first. Photo placeholders reserve their height (CommentPhoto), so scrollHeight is final.
  useLayoutEffect(() => {
    const list = listRef.current
    if (list && stickToBottomRef.current) list.scrollTop = list.scrollHeight
  }, [commentsQuery.data])

  const trackScroll = () => {
    const list = listRef.current
    if (!list) return
    stickToBottomRef.current = list.scrollHeight - list.scrollTop - list.clientHeight < 24
  }

  const addMutation = useMutation({
    mutationFn: ({ text, file }: { text: string; file: File | null }) =>
      adapter.addComment(trainingId, text, file),
    onSuccess: () => {
      stickToBottomRef.current = true
      setBody('')
      clearPhoto()
      setError(null)
      void queryClient.invalidateQueries({ queryKey: ['training-comments', trainingId] })
    },
    onError: (e: Error) => setError(e.message),
  })

  // After the render that re-enables the add-photo button: focusing it while still disabled does nothing.
  useEffect(() => {
    if (photo || !refocusAddPhotoRef.current) return
    refocusAddPhotoRef.current = false
    addPhotoButtonRef.current?.focus()
  }, [photo])

  const removePhoto = () => {
    refocusAddPhotoRef.current = true
    clearPhoto()
  }

  // The preview's object URL is released when it is replaced AND when the thread unmounts. It used
  // to be revoked only on clear, so closing the card with a photo picked kept the image in memory.
  useEffect(() => () => {
    if (photoPreview) URL.revokeObjectURL(photoPreview)
  }, [photoPreview])

  const clearPhoto = () => {
    setPhoto(null)
    setPhotoPreview(null)
  }

  const pickPhoto = async (e: ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    // Reset immediately, so picking the same file twice in a row still fires a change event.
    e.target.value = ''
    if (!file) return

    const validationError = validateImageFile(file, PHOTO_TYPES)
    if (validationError) {
      setError(validationError)
      return
    }

    setError(null)
    try {
      // Shrunk here rather than on the server: it saves the upload, and the canvas pass is also
      // what strips EXIF, so location never leaves the device in the first place.
      const compressed = await compressImage(file, TRAINING_PHOTO_COMPRESSION)
      clearPhoto()
      setPhoto(compressed)
      setPhotoPreview(URL.createObjectURL(compressed))
    } catch {
      // Phones shoot HEIC; the canvas pass turns it into the JPEG the server expects, but only in
      // a browser that can decode it. Where it cannot, the message has to say what to do instead.
      setError(t(isHeic(file) ? 'comments.photoUnreadableHeic' : 'comments.photoUnreadable'))
    }
  }

  const submit = (e: FormEvent) => {
    e.preventDefault()
    const text = body.trim()
    if ((!text && !photo) || addMutation.isPending) return
    addMutation.mutate({ text, file: photo })
  }

  const isMine = (fromCoach: boolean) => (adapter.role === 'coach') === fromCoach

  return (
    <div className="space-y-3">
      <h4 className="text-sm font-medium text-surface-300">{t('comments.title')}</h4>

      {commentsQuery.isLoading ? (
        <LoadingSpinner size="sm" />
      ) : commentsQuery.data && commentsQuery.data.length > 0 ? (
        <ul ref={listRef} onScroll={trackScroll} className="max-h-56 space-y-2 overflow-y-auto pr-1">
          {commentsQuery.data.map(comment => (
            <li key={comment.id} className={clsx('flex', isMine(comment.fromCoach) ? 'justify-end' : 'justify-start')}>
              <div className={clsx(
                'max-w-[85%] rounded-lg px-3 py-2 text-sm',
                isMine(comment.fromCoach)
                  ? 'bg-primary-600/20 text-surface-100'
                  : 'bg-surface-800 text-surface-200',
              )}>
                {comment.body && <p className="whitespace-pre-wrap">{comment.body}</p>}
                {comment.photo && (
                  <CommentPhoto photo={comment.photo} commentId={comment.id} adapter={adapter} />
                )}
                <p className="mt-1 text-[11px] text-surface-500">
                  {comment.authorName ?? t('comments.deletedAuthor')}
                  {' · '}
                  {new Date(comment.createdAt).toLocaleString('pl-PL', {
                    day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit',
                  })}
                </p>
              </div>
            </li>
          ))}
        </ul>
      ) : (
        <p className="text-sm text-surface-500">{t('comments.empty')}</p>
      )}

      <form onSubmit={submit} className="space-y-2">
        <label htmlFor="comment-body" className="sr-only">{t('comments.placeholder')}</label>
        <textarea
          id="comment-body"
          className="min-h-16 w-full rounded-lg border border-surface-700 bg-surface-800 px-3 py-2 text-sm text-surface-100 focus:outline-none focus:ring-2 focus:ring-primary-500"
          placeholder={t('comments.placeholder')}
          value={body}
          maxLength={1000}
          onChange={e => setBody(e.target.value)}
        />

        {photoPreview && (
          <div className="flex items-center gap-3 rounded-lg bg-surface-800 p-2">
            <img src={photoPreview} alt={t('comments.photoAlt')} className="h-16 w-16 rounded object-cover" />
            <p className="flex-1 text-xs text-surface-400">{t('comments.photoReady')}</p>
            <button
              type="button"
              onClick={removePhoto}
              className="rounded p-1 text-surface-400 transition-colors hover:bg-surface-700 hover:text-surface-200"
              aria-label={t('comments.photoRemove')}
            >
              <X className="h-4 w-4" />
            </button>
          </div>
        )}

        {error && (
          <p role="alert" className="rounded bg-rose-500/10 px-3 py-2 text-sm text-rose-300">{error}</p>
        )}

        <div className="flex items-center justify-between gap-3">
          <div>
            <input
              ref={fileInputRef}
              type="file"
              accept={PHOTO_ACCEPT}
              className="hidden"
              onChange={pickPhoto}
            />
            <Button
              ref={addPhotoButtonRef}
              type="button"
              variant="secondary"
              size="sm"
              onClick={() => fileInputRef.current?.click()}
              disabled={!!photo}
            >
              <ImagePlus className="mr-1.5 h-4 w-4" />
              {t('comments.addPhoto')}
            </Button>
          </div>
          <Button type="submit" variant="secondary" size="sm"
            loading={addMutation.isPending} disabled={!body.trim() && !photo}>
            <Send className="mr-1.5 h-4 w-4" />
            {t('comments.send')}
          </Button>
        </div>

        {/* Said before anything is picked, not after: a warning about other people's data is only
            useful while there is still a choice to make. */}
        <p className="text-[11px] leading-relaxed text-surface-500">{t('comments.photoHint')}</p>
      </form>
    </div>
  )
}

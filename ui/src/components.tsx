import { ApiError, NetworkError } from './api'

/** Shows an API, network or unexpected error in one consistent box. Renders nothing for null. */
export function ErrorMessage({ error }: { error: unknown }) {
  if (!error) return null
  let message: string
  if (error instanceof ApiError || error instanceof NetworkError) message = error.message
  else if (error instanceof Error) message = `Something went wrong: ${error.message}`
  else message = 'Something went wrong.'
  return (
    <p className="error" role="alert">
      {message}
    </p>
  )
}

export function formatDateTime(iso: string): string {
  return new Date(iso).toLocaleString('en-IN', { dateStyle: 'medium', timeStyle: 'short' })
}

import { useCallback, useEffect, useRef, useState } from 'react'

// A list read with keyset pagination: load the first page, then "Load more" passes the last nextCursor
// back. New items are appended, so nothing shifts or repeats even if new rows arrive meanwhile (they are
// newer than page one and simply aren't shown until a reload).

export interface PageResult<T, C> {
  items: T[]
  nextCursor: C | null
}

export interface Paged<T> {
  items: T[]
  hasMore: boolean
  loading: boolean
  /** True once the first page has arrived (so "empty" can be told apart from "not loaded yet"). */
  loaded: boolean
  error: unknown
  loadMore(): void
  reload(): void
}

/**
 * @param load fetches one page; null cursor = first page.
 * @param key  when it changes, the list starts over (e.g. a different account id).
 */
export function usePaged<T, C>(load: (cursor: C | null) => Promise<PageResult<T, C>>, key: string): Paged<T> {
  const [items, setItems] = useState<T[]>([])
  const [nextCursor, setNextCursor] = useState<C | null>(null)
  const [loaded, setLoaded] = useState(false)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<unknown>(null)

  // Refs hold values that must not trigger re-renders. `generation` drops answers to requests made for an
  // older list (after reload, a key change, or React StrictMode's mount-unmount-mount in development).
  // `inFlight` stops a double click on "Load more" from fetching the same page twice: state updates are
  // asynchronous, so a disabled button alone can't catch two clicks in the same tick.
  const loadRef = useRef(load)
  loadRef.current = load
  const generation = useRef(0)
  const inFlight = useRef(false)

  const fetchPage = useCallback(async (cursor: C | null, replace: boolean) => {
    const gen = generation.current
    inFlight.current = true
    setLoading(true)
    setError(null)
    try {
      const page = await loadRef.current(cursor)
      if (gen !== generation.current) return
      setItems((prev) => (replace ? page.items : [...prev, ...page.items]))
      setNextCursor(page.nextCursor)
      setLoaded(true)
    } catch (e) {
      if (gen === generation.current) setError(e)
    } finally {
      if (gen === generation.current) {
        inFlight.current = false
        setLoading(false)
      }
    }
  }, [])

  const reload = useCallback(() => {
    generation.current++
    inFlight.current = false
    fetchPage(null, true)
  }, [fetchPage])

  useEffect(() => {
    setItems([])
    setNextCursor(null)
    setLoaded(false)
    reload()
    return () => {
      generation.current++
    }
  }, [key, reload])

  const loadMore = useCallback(() => {
    if (inFlight.current || nextCursor === null) return
    fetchPage(nextCursor, false)
  }, [fetchPage, nextCursor])

  return { items, hasMore: nextCursor !== null, loading, loaded, error, loadMore, reload }
}

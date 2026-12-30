import { Component, createRef, useLayoutEffect, useRef, type ReactNode } from 'react'

export const reduced = () => matchMedia('(prefers-reduced-motion: reduce)').matches
const ease = 'cubic-bezier(.2,.8,.25,1)'

export function useNavigation(path: string, ready: boolean) {
  const ref = useRef<HTMLElement>(null)
  const previous = useRef(-1)
  useLayoutEffect(() => {
    const nav = ref.current
    if (!nav) return
    const active = nav.querySelector<HTMLElement>('a.active')
    if (!active) {
      nav.removeAttribute('data-ready')
      return
    }
    const index = Array.from(nav.children).indexOf(active)
    const page = document.querySelector<HTMLElement>('main > .enter')
    if (page && previous.current >= 0 && previous.current !== index)
      page.style.setProperty('--slide', index > previous.current ? '10px' : '-10px')
    previous.current = index
    let frame = 0
    const align = () => {
      cancelAnimationFrame(frame)
      frame = requestAnimationFrame(() => {
        nav.style.setProperty('--x', active.offsetLeft + 'px')
        nav.style.setProperty('--y', active.offsetTop + 'px')
        nav.style.setProperty('--w', active.offsetWidth + 'px')
        nav.style.setProperty('--h', active.offsetHeight + 'px')
        nav.dataset.ready = ''
      })
    }
    align()
    const observer = new ResizeObserver(align)
    observer.observe(nav)
    return () => {
      cancelAnimationFrame(frame)
      observer.disconnect()
    }
  }, [path, ready])
  return ref
}

type WallProps = { className: string; group: string; order: string; children: ReactNode }
type Positions = Map<Element, DOMRect>

// Capture visible positions before React commits view, sort or membership changes.
export class MotionWall extends Component<WallProps, {}, {before: Positions; cards: Set<Element>} | null> {
  root = createRef<HTMLDivElement>()
  visible() {
    const result: Positions = new Map()
    for (const card of Array.from(this.root.current!.children)) {
      const rect = card.getBoundingClientRect()
      if (rect.bottom > 0 && rect.top < innerHeight) result.set(card, rect)
    }
    return result
  }
  getSnapshotBeforeUpdate(prev: WallProps) {
    if (reduced() || !this.root.current!.childElementCount || prev.group !== this.props.group ||
        (prev.order === this.props.order && prev.className === this.props.className)) return null
    return { before: this.visible(), cards: new Set(Array.from(this.root.current!.children)) }
  }
  componentDidUpdate(_: WallProps, __: unknown, snapshot: {before: Positions; cards: Set<Element>} | null) {
    if (!snapshot) return
    const {before,cards} = snapshot
    for (const [card, rect] of this.visible()) {
      const old = before.get(card)
      if (!old) {
        if (!cards.has(card) && card.children.length && cards.size < this.root.current!.childElementCount)
          card.animate([{ boxShadow: '0 0 0 3px var(--violet)' }, { boxShadow: '0 0 0 0 transparent' }],
            {duration: 900, easing: 'ease-out'})
        continue
      }
      const x = old.left - rect.left, y = old.top - rect.top
      if (x || y) card.animate([{ translate: x + 'px ' + y + 'px' }, { translate: '0 0' }],
        { duration: 280, easing: ease })
    }
  }
  render() {
    return <div ref={this.root} className={this.props.className}>{this.props.children}</div>
  }
}

export function signalUpload(start?: { x: number; y: number }) {
  if (reduced()) return
  const button = document.querySelector<HTMLElement>('.bell')
  const end = button?.getBoundingClientRect()
  if (!button || !end?.width) return
  if (start) {
    const dot = document.createElement('span')
    dot.className = 'upload-flight'
    document.body.append(dot)
    const flight = dot.animate([
      { transform: 'translate('+start.x+'px,'+start.y+'px) scale(1)' },
      { transform: 'translate('+(end.left+end.width/2)+'px,'+(end.top+end.height/2)+'px) scale(.3)' }
    ], { duration: 350, easing: ease })
    flight.onfinish = flight.oncancel = () => dot.remove()
  }
  button.animate([{ scale: '1' },{ scale: '1.18' },{ scale: '1' }], { duration: 300, delay: start ? 300 : 0 })
}

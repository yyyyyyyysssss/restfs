export function Brand() {
  return (
    <span className="brand">
      <img src="/console/mark.svg" alt="" />
      RestFS
    </span>
  )
}

export function Art() {
  return (
    <svg className="art" viewBox="0 0 780 380" aria-hidden="true">
      <defs>
        <linearGradient id="back" x2=".3" y2="1">
          <stop stopColor="#a6baff" />
          <stop offset=".4" stopColor="#6266fa" />
          <stop offset="1" stopColor="#383ccf" />
        </linearGradient>
        <linearGradient id="front" x1=".15" y1="0" x2=".34" y2="1">
          <stop stopColor="#c2dfff" />
          <stop offset=".32" stopColor="#96aaff" />
          <stop offset="1" stopColor="#5c5df6" />
        </linearGradient>
        <linearGradient id="paper" x1="0" y1="0" x2="1" y2="1">
          <stop stopColor="#fff" />
          <stop offset="1" stopColor="#dce4ff" />
        </linearGradient>
        <linearGradient id="peach" x1="0" y1="0" x2=".4" y2="1">
          <stop stopColor="#ffdf9e" />
          <stop offset="1" stopColor="#f88869" />
        </linearGradient>
        <radialGradient id="sphere" cx=".25" cy=".2" r=".8">
          <stop stopColor="#fff" />
          <stop offset=".35" stopColor="#dce9ff" />
          <stop offset="1" stopColor="#7967fa" />
        </radialGradient>
        <filter id="blur" x="-100%" y="-150%" width="300%" height="400%">
          <feGaussianBlur stdDeviation="12" />
        </filter>
      </defs>
      <ellipse cx="428" cy="333" rx="150" ry="13" fill="#4435c6" opacity=".26" filter="url(#blur)" />
      <g className="orbit" transform="rotate(-16 404 204)" stroke="white" fill="none">
        <ellipse cx="404" cy="204" rx="361" ry="79" opacity=".9" />
        <ellipse cx="404" cy="204" rx="335" ry="63" strokeDasharray="4 10" />
      </g>
      <g className="float">
        <g transform="rotate(-9 430 198)">
          <path
            d="M302 126 Q302 102 326 102 H396 L424 128 H546 Q567 128 567 149 V277 Q567 304 542 304 H329 Q302 304 302 278Z"
            stroke="#4953d8"
            strokeWidth="5"
            fill="url(#back)"
          />
          <g className="paper">
            <g transform="rotate(-12 415 190)">
              <rect x="337" y="75" width="145" height="172" rx="12" fill="#9ea9ff" />
              <rect
                x="337"
                y="72"
                width="145"
                height="172"
                rx="12"
                fill="url(#paper)"
                stroke="white"
                strokeWidth="3"
              />
              <rect x="357" y="94" width="43" height="9" rx="4.5" fill="#8b80ff" />
              {[115, 130, 145].map((y) => (
                <rect key={y} x="357" y={y} width="99" height="5" rx="2.5" fill="#c9d2fc" />
              ))}
            </g>
            <g transform="rotate(16 487 153)">
              <rect x="411" y="61" width="146" height="162" rx="15" fill="#918aff" />
              <rect
                x="411"
                y="57"
                width="146"
                height="162"
                rx="15"
                fill="url(#paper)"
                stroke="white"
                strokeWidth="3"
              />
              <rect x="424" y="70" width="120" height="94" rx="9" fill="#bbddff" />
              <circle cx="508" cy="95" r="16" fill="url(#peach)" />
              <path d="M424 146 L464 101 Q469 97 475 102 L531 164 H432 Q424 164 424 156Z" fill="#8984fa" />
              <path d="M464 164 L514 122 Q520 118 526 122 L544 136 V158 Q544 164 536 164Z" fill="#5759dc" />
            </g>
          </g>
          <path
            d="M308 177 Q309 158 329 158 H416 Q424 158 432 167 L445 181 H574 Q599 181 593 204 L568 291 Q563 309 542 309 H326 Q305 309 305 285Z"
            fill="#4547e3"
          />
          <path
            d="M309 176 Q310 155 331 155 H409 Q419 155 426 163 L442 179 H573 Q593 179 589 199 L565 285 Q561 302 540 302 H327 Q306 302 306 283Z"
            fill="url(#front)"
            stroke="#d7edff"
            strokeWidth="2"
          />
          <path d="M311 178 H410 L432 197 H584" stroke="#fff" strokeWidth="1" fill="none" opacity=".36" />
          <path
            d="M421 248 H463 M427 236 H457"
            stroke="#fff"
            strokeLinecap="round"
            strokeWidth="8"
            opacity=".9"
          />
        </g>
      </g>
      <g className="plane">
        <path
          d="M80 221 Q173 246 234 166"
          stroke="#8888ef"
          strokeDasharray="6 8"
          fill="none"
          strokeWidth="2"
        />
        <path d="M177 142 L268 111 L238 183 L220 157Z" fill="#fff" />
        <path d="M220 157 L268 111 L210 151 L214 177Z" fill="#8986fc" />
        <path d="M214 177 L220 157 L227 167Z" fill="#5257de" />
      </g>
      <circle className="bob" cx="631" cy="224" r="26" fill="url(#peach)" />
      <circle className="bob" cx="287" cy="280" r="14" fill="url(#sphere)" />
      <circle cx="612" cy="87" r="10" fill="url(#sphere)" />
      {[
        [314, 55],
        [670, 141],
        [217, 263],
        [542, 324],
        [112, 187],
        [707, 211],
      ].map(([x, y], i) => (
        <path
          key={x}
          className="star"
          style={{ animationDelay: i * 0.43 + 's' }}
          transform={'translate(' + x + ' ' + y + ')'}
          d="M0 -13 Q1 -1 11 0 Q1 1 0 13 Q-1 1 -11 0 Q-1 -1 0 -13"
          fill="white"
        />
      ))}
    </svg>
  )
}

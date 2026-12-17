import { useMemo } from 'react';
import type { ComponentHealthStatus } from '../types/opspilot';

interface TopologyReductionSvgProps {
  rootCauses: ComponentHealthStatus[];
  cascadingNodes: ComponentHealthStatus[];
  /** 体检 / 刷新进行中时叠一层扫描光带 */
  busy?: boolean;
}

interface PositionedNode {
  comp: ComponentHealthStatus;
  x: number;
  y: number;
  w: number;
  h: number;
}

interface EdgePath {
  id: string;
  d: string;
  x1: number;
  y1: number;
  x2: number;
  y2: number;
}

function truncateText(text: string, maxLen: number): string {
  return text.length > maxLen ? `${text.slice(0, maxLen - 1)}…` : text;
}

function extractPortOrEndpoint(endpoint: string): string {
  const cleaned = endpoint.replace(/^https?:\/\//, '');
  return truncateText(cleaned, 34);
}

export function TopologyReductionSvg({
  rootCauses,
  cascadingNodes,
  busy = false,
}: TopologyReductionSvgProps) {
  const layout = useMemo(() => {
    const cardW = 340;
    const cardH = 82;
    const gapY = 20;
    const topOffset = 50;
    const bottomPad = 24;
    const leftX = 28;
    const rightX = 492;
    const rows = Math.max(rootCauses.length, cascadingNodes.length, 1);
    const contentH = rows * cardH + Math.max(0, rows - 1) * gapY;
    const svgHeight = Math.max(264, topOffset + contentH + bottomPad);

    const calcColumn = (items: ComponentHealthStatus[], x: number): PositionedNode[] => {
      const colH = items.length * cardH + Math.max(0, items.length - 1) * gapY;
      const startY = topOffset + Math.max(0, (contentH - colH) / 2);
      return items.map((comp, idx) => ({
        comp,
        x,
        y: startY + idx * (cardH + gapY),
        w: cardW,
        h: cardH,
      }));
    };

    const leftNodes = calcColumn(rootCauses, leftX);
    const rightNodes = calcColumn(cascadingNodes, rightX);

    const edges: EdgePath[] = [];
    for (const target of rightNodes) {
      let matched = 0;
      for (const source of leftNodes) {
        const directDep = target.comp.dependsOn?.includes(source.comp.id);
        const blockedByMatch = target.comp.blockedBy?.some(
          (b) => b === source.comp.name || b === source.comp.id || b.includes(source.comp.id),
        );
        if (directDep || blockedByMatch) {
          matched += 1;
          const x1 = source.x + source.w;
          const y1 = source.y + source.h / 2;
          const x2 = target.x;
          const y2 = target.y + target.h / 2;
          const cx = (x1 + x2) / 2;
          edges.push({
            id: `${source.comp.id}->${target.comp.id}`,
            d: `M ${x1} ${y1} C ${cx} ${y1}, ${cx} ${y2}, ${x2} ${y2}`,
            x1,
            y1,
            x2,
            y2,
          });
        }
      }
      // Fallback if metadata didn't spell out blockedBy but cascading exists
      if (matched === 0 && leftNodes.length > 0) {
        const source = leftNodes[0];
        const x1 = source.x + source.w;
        const y1 = source.y + source.h / 2;
        const x2 = target.x;
        const y2 = target.y + target.h / 2;
        const cx = (x1 + x2) / 2;
        edges.push({
          id: `${source.comp.id}->${target.comp.id}`,
          d: `M ${x1} ${y1} C ${cx} ${y1}, ${cx} ${y2}, ${x2} ${y2}`,
          x1,
          y1,
          x2,
          y2,
        });
      }
    }

    return { svgHeight, rows, leftNodes, rightNodes, edges };
  }, [rootCauses, cascadingNodes]);

  const ariaSummary = `依赖拓扑归约图：${rootCauses.length} 个真正源头（${rootCauses
    .map((n) => n.name)
    .join('、')}）引发 ${cascadingNodes.length} 个被连累服务（${cascadingNodes
    .map((n) => n.name)
    .join('、') || '无'}）。`;

  return (
    <section className="ops-topo-frame" aria-label="依赖拓扑根因归约图">
      {busy && <div className="ops-topo-scan" aria-hidden="true" />}
      {/* 顶栏眉题与图例 */}
      <div className="px-4 py-3 border-b border-line-1 flex items-center justify-between gap-3 flex-wrap bg-[rgba(13,15,18,0.72)]">
        <div className="flex items-center gap-4 flex-wrap">
          <span className="ops-eyebrow text-ink-2">DEPENDENCY TOPOLOGY REDUCTION</span>
          <div className="flex items-center gap-3 ops-mono text-[11px]">
            <span className="inline-flex items-center gap-1.5 text-flame">
              <span className="ops-dot ops-dot-flame !w-2 !h-2" aria-hidden="true" />
              <span>ROOT CAUSE ({rootCauses.length})</span>
            </span>
            <span className="inline-flex items-center gap-1.5 text-amber">
              <span className="ops-dot ops-dot-amber !w-2 !h-2" aria-hidden="true" />
              <span>CASCADED ({cascadingNodes.length})</span>
            </span>
          </div>
        </div>
        <span className="text-xs text-ink-3">
          先修左侧「真正源头」，右侧「被连累服务」将随之恢复
        </span>
      </div>

      {/* 手绘 SVG 拓扑归约画布 */}
      <div className="w-full overflow-x-auto scroller">
        <svg
          viewBox={`0 0 860 ${layout.svgHeight}`}
          className="w-full min-w-[640px] h-auto block"
          style={{ maxBlockSize: layout.rows > 2 ? '440px' : '340px' }}
          role="img"
          aria-label={ariaSummary}
        >
          <title>{ariaSummary}</title>
          <defs>
            <linearGradient id="opsTopoEdgeGrad" x1="0%" y1="0%" x2="100%" y2="0%">
              <stop offset="0%" stopColor="#FF5B33" />
              <stop offset="100%" stopColor="#FFB224" />
            </linearGradient>
            <marker
              id="opsTopoArrow"
              viewBox="0 0 10 10"
              refX="8"
              refY="5"
              markerWidth="6"
              markerHeight="6"
              orient="auto-start-reverse"
            >
              <path d="M 1 1.5 L 8.5 5 L 1 8.5 z" fill="#FFB224" />
            </marker>
          </defs>

          {/* 列眉题 */}
          <text
            x="28"
            y="29"
            fill="#FF5B33"
            fontFamily="var(--font-mono)"
            fontSize="10.5"
            fontWeight="600"
            letterSpacing="2"
          >
            ROOT CAUSE · 真正源头
          </text>
          <text
            x="492"
            y="29"
            fill="#FFB224"
            fontFamily="var(--font-mono)"
            fontSize="10.5"
            fontWeight="600"
            letterSpacing="2"
          >
            CASCADED · 被连累服务
          </text>

          {/* 中央传播标尺 */}
          <line
            x1="430"
            y1="44"
            x2="430"
            y2={layout.svgHeight - 18}
            stroke="rgba(255,255,255,0.06)"
            strokeDasharray="2 4"
          />

          {/* 贝塞尔因果连线（2.4s 流动虚线 + 沿路径传播的「故障脉冲」粒子） */}
          {layout.edges.map((edge, edgeIdx) => (
            <g key={edge.id}>
              <path
                d={edge.d}
                fill="none"
                stroke="rgba(255, 178, 36, 0.16)"
                strokeWidth="2"
              />
              <path
                d={edge.d}
                fill="none"
                stroke="url(#opsTopoEdgeGrad)"
                strokeWidth="1.6"
                markerEnd="url(#opsTopoArrow)"
                className="ops-topo-edge"
              />
              <circle cx={edge.x1} cy={edge.y1} r="3.5" fill="#FF5B33" />
              <circle cx={edge.x2} cy={edge.y2} r="3" fill="#08090B" stroke="#FFB224" strokeWidth="1.5" />
              <circle r="2.6" fill="#FFE3A1" className="ops-topo-packet">
                <animateMotion
                  dur="2.6s"
                  begin={`${(edgeIdx % 4) * 0.55}s`}
                  repeatCount="indefinite"
                  path={edge.d}
                />
                <animate
                  attributeName="opacity"
                  values="0;1;1;0"
                  keyTimes="0;0.12;0.82;1"
                  dur="2.6s"
                  begin={`${(edgeIdx % 4) * 0.55}s`}
                  repeatCount="indefinite"
                />
              </circle>
            </g>
          ))}

          {/* 左侧：真正源头节点 */}
          {layout.leftNodes.map((node) => (
            <g key={node.comp.id} transform={`translate(${node.x}, ${node.y})`}>
              <rect
                x="-4"
                y="-4"
                width={node.w + 8}
                height={node.h + 8}
                rx="13"
                fill="none"
                stroke="rgba(255, 91, 51, 0.45)"
                strokeWidth="1"
                className="ops-topo-halo"
              />
              <rect
                width={node.w}
                height={node.h}
                rx="10"
                fill="rgba(255, 91, 51, 0.08)"
                stroke="rgba(255, 91, 51, 0.55)"
                strokeWidth="1"
              />
              <rect
                x="0"
                y="14"
                width="3"
                height={node.h - 28}
                rx="1.5"
                fill="#FF5B33"
                className="ops-topo-root-bar"
              />
              <text
                x="16"
                y="27"
                fill="#F4F2EC"
                fontFamily="var(--font-sans)"
                fontSize="13"
                fontWeight="600"
              >
                {truncateText(node.comp.name, 26)}
              </text>
              <text
                x="16"
                y="47"
                fill="#8E918C"
                fontFamily="var(--font-mono)"
                fontSize="11"
              >
                {extractPortOrEndpoint(node.comp.endpoint)}
              </text>
              <circle cx="20" cy="65" r="3" fill="#FF5B33" />
              <text
                x="30"
                y="68.5"
                fill="#FF5B33"
                fontFamily="var(--font-mono)"
                fontSize="10.5"
              >
                {truncateText(node.comp.detail || '端口未监听 · 一级根因', 28)}
              </text>
            </g>
          ))}

          {/* 右侧：被连累服务节点 */}
          {layout.rightNodes.length === 0 ? (
            <g transform="translate(492, 96)">
              <rect
                width="340"
                height="72"
                rx="10"
                fill="rgba(255,255,255,0.02)"
                stroke="rgba(255,255,255,0.12)"
                strokeDasharray="4 4"
              />
              <text
                x="170"
                y="40"
                textAnchor="middle"
                fill="#8E918C"
                fontFamily="var(--font-sans)"
                fontSize="12"
              >
                当前无连带受损服务
              </text>
            </g>
          ) : (
            layout.rightNodes.map((node) => (
              <g key={node.comp.id} transform={`translate(${node.x}, ${node.y})`}>
                <rect
                  width={node.w}
                  height={node.h}
                  rx="10"
                  fill="rgba(255, 178, 36, 0.08)"
                  stroke="rgba(255, 178, 36, 0.50)"
                  strokeWidth="1"
                />
                <rect
                  x="0"
                  y="14"
                  width="3"
                  height={node.h - 28}
                  rx="1.5"
                  fill="#FFB224"
                  className="ops-topo-cascade-bar"
                />
                <text
                  x="16"
                  y="27"
                  fill="#F4F2EC"
                  fontFamily="var(--font-sans)"
                  fontSize="13"
                  fontWeight="600"
                >
                  {truncateText(node.comp.name, 26)}
                </text>
                <text
                  x="16"
                  y="47"
                  fill="#8E918C"
                  fontFamily="var(--font-mono)"
                  fontSize="11"
                >
                  {extractPortOrEndpoint(node.comp.endpoint)}
                </text>
                <circle cx="20" cy="65" r="3" fill="#FFB224" />
                <text
                  x="30"
                  y="68.5"
                  fill="#FFB224"
                  fontFamily="var(--font-mono)"
                  fontSize="10.5"
                >
                  {truncateText(
                    node.comp.blockedBy.length > 0
                      ? `受阻于 ${node.comp.blockedBy.join(' / ')}`
                      : '受上游依赖故障连累',
                    30,
                  )}
                </text>
              </g>
            ))
          )}
        </svg>
      </div>

      {/* 无障碍文本摘要与可折叠文字明细（完整保留原文字信息） */}
      <p className="sr-only">{ariaSummary}</p>
      <details className="border-t border-line-1 bg-[rgba(13,15,18,0.65)]">
        <summary className="px-4 py-2 text-[11.5px] ops-mono text-ink-3 hover:text-ink-1 cursor-pointer select-none list-none flex items-center gap-2">
          <span>查看文字版归约明细（源头 {rootCauses.length} · 连累 {cascadingNodes.length}）</span>
        </summary>
        <div className="px-4 pb-3 pt-1 grid grid-cols-1 md:grid-cols-2 gap-3 text-xs border-t border-line-1">
          <div className="flex flex-col gap-1.5 pt-2">
            <span className="ops-mono text-flame font-semibold">真正源头（优先恢复）：</span>
            <div className="flex items-center gap-1.5 flex-wrap">
              {rootCauses.map((n) => (
                <span key={n.id} className="ops-badge ops-badge-danger">
                  {n.name}
                </span>
              ))}
            </div>
          </div>
          <div className="flex flex-col gap-1.5 pt-2">
            <span className="ops-mono text-amber font-semibold">被连累的服务：</span>
            <div className="flex items-center gap-1.5 flex-wrap">
              {cascadingNodes.length === 0 ? (
                <span className="text-ink-3">目前没有被连累的其他服务</span>
              ) : (
                cascadingNodes.map((n) => (
                  <span key={n.id} className="ops-badge ops-badge-warn">
                    {n.name}
                  </span>
                ))
              )}
            </div>
          </div>
        </div>
      </details>
    </section>
  );
}

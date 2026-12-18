import type { SessionTabData } from '../components/ChatHeader/types';

/**
 * Whether a tab has a turn that is still running.
 *
 * <p>The tab's explicit {@code activeTurnId} is the only authority: {@code 0}
 * is the local optimistic pending sentinel and positive values are host turn
 * ids. {@code loading} and {@code streamingActive} are auxiliary projections
 * (history/restore loading and stream rendering) and must never make a turn
 * appear busy or idle on their own.</p>
 */
export function isTabTurnActive(
  tab: Pick<SessionTabData, 'activeTurnId'> | null | undefined,
): boolean {
  return tab?.activeTurnId != null;
}

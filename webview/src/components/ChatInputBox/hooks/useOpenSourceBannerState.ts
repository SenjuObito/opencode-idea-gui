import { useCallback, useState } from 'react';
import { forceWebviewRepaint } from '../../../utils/forceWebviewRepaint';

const BANNER_DISMISSED_KEY = 'opencode.openSourceBannerDismissed';

/**
 * Whether the open-source promo banner above the composer should be shown.
 * Dismissal is persisted so the banner does not come back on every reload.
 */
export function useOpenSourceBannerState() {
  const [showOpenSourceBanner, setShowOpenSourceBanner] = useState(() => {
    try {
      return !window.localStorage.getItem(BANNER_DISMISSED_KEY);
    } catch {
      return true;
    }
  });

  const handleDismissOpenSourceBanner = useCallback(() => {
    try {
      window.localStorage.setItem(BANNER_DISMISSED_KEY, 'true');
    } catch {
      // Storage may be unavailable; still hide it for this session.
    }
    setShowOpenSourceBanner(false);
    // JCEF sometimes keeps the old frame after a layout change this close to
    // the editor edge; force a repaint so the banner cannot linger as a ghost.
    forceWebviewRepaint('open-source-banner-dismissed');
  }, []);

  return {
    showOpenSourceBanner,
    handleDismissOpenSourceBanner,
  };
}

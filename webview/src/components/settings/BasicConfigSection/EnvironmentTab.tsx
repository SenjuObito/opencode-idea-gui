import { CodiconSvg } from '../../CodiconSvg';
import styles from './style.module.less';
import { useTranslation } from 'react-i18next';
import { SettingInfoIcon } from './SettingInfoIcon';

export interface EnvironmentTabProps {
  nodePath?: string;
  onNodePathChange?: (path: string) => void;
  onSaveNodePath?: () => void;
  savingNodePath?: boolean;
  nodeVersion?: string | null;
  minNodeVersion?: number;
  opencodeCliPath?: string;
  onOpencodeCliPathChange?: (path: string) => void;
  onSaveOpencodeCliPath?: () => void;
  savingOpencodeCliPath?: boolean;
  workingDirectory?: string;
  onWorkingDirectoryChange?: (dir: string) => void;
  onSaveWorkingDirectory?: () => void;
  savingWorkingDirectory?: boolean;
}

const EnvironmentTab = ({
  nodePath = '',
  onNodePathChange = () => {},
  onSaveNodePath = () => {},
  savingNodePath = false,
  nodeVersion,
  minNodeVersion = 18,
  opencodeCliPath = '',
  onOpencodeCliPathChange = () => {},
  onSaveOpencodeCliPath = () => {},
  savingOpencodeCliPath = false,
  workingDirectory = '',
  onWorkingDirectoryChange = () => {},
  onSaveWorkingDirectory = () => {},
  savingWorkingDirectory = false,
}: EnvironmentTabProps) => {
  const { t } = useTranslation();

  // Parse the major version number
  const parseMajorVersion = (version: string | null | undefined): number => {
    if (!version) return 0;
    const versionStr = version.startsWith('v') ? version.substring(1) : version;
    const dotIndex = versionStr.indexOf('.');
    if (dotIndex > 0) {
      return parseInt(versionStr.substring(0, dotIndex), 10) || 0;
    }
    return parseInt(versionStr, 10) || 0;
  };

  const majorVersion = parseMajorVersion(nodeVersion);
  const isVersionTooLow = nodeVersion && majorVersion > 0 && majorVersion < minNodeVersion;

  return (
    <div className={styles.tabContent}>
      {/* Node.js runtime card */}
      <div className={styles.groupCard}>
        <div className={styles.groupCardHeader}>
          <div className={styles.groupCardTitleRow}>
            <h4 className={styles.groupCardTitle}>{t('settings.basic.nodePath.label')}</h4>
            {nodeVersion && (
              <span className={`${styles.versionBadge} ${isVersionTooLow ? styles.versionBadgeError : styles.versionBadgeOk}`}>
                {nodeVersion}
              </span>
            )}
          </div>
          <p className={styles.groupCardDesc}>
            {t('settings.basic.nodePath.hintText')}
          </p>
        </div>

        <div className={styles.settingRow}>
          <div className={styles.settingRowMeta}>
            <span className={styles.settingRowLabel}>
              {t('settings.basic.nodePath.label')}
              <SettingInfoIcon text={`${t('settings.basic.nodePath.hint')} ${t('settings.basic.nodePath.hintCommand')}`} />
            </span>
          </div>
          <div className={styles.settingRowControl}>
            <div className={styles.compactInputGroup}>
              <input
                type="text"
                className={styles.compactPathInput}
                placeholder={t('settings.basic.nodePath.placeholder')}
                value={nodePath}
                onChange={(e) => onNodePathChange(e.target.value)}
              />
              <button
                type="button"
                className={styles.compactSaveBtn}
                onClick={onSaveNodePath}
                disabled={savingNodePath}
              >
                {savingNodePath && (
                  <CodiconSvg name="loading" spin className="codicon codicon-loading" />
                )}
                {t('common.save')}
              </button>
            </div>
          </div>
        </div>

        <div className={styles.envHintStrip}>
          <CodiconSvg name="info" className="codicon codicon-info" />
          <span>
            {t('settings.basic.nodePath.hint')} <code>{t('settings.basic.nodePath.hintCommand')}</code>
          </span>
        </div>
      </div>

      {isVersionTooLow && (
        <div className={styles.envVersionWarning}>
          <CodiconSvg name="warning" className="codicon codicon-warning" />
          <span>{t('settings.basic.nodePath.versionTooLow', { minVersion: minNodeVersion })}</span>
        </div>
      )}

      {/* OpenCode paths card */}
      <div className={styles.groupCard}>
        <div className={styles.groupCardHeader}>
          <h4 className={styles.groupCardTitle}>{t('settings.basic.opencodeCliPath.label')}</h4>
          <p className={styles.groupCardDesc}>
            {t('settings.basic.opencodeCliPath.hint')}
          </p>
        </div>

        {/* OpenCode CLI path */}
        <div className={styles.settingRow}>
          <div className={styles.settingRowMeta}>
            <span className={styles.settingRowLabel}>
              {t('settings.basic.opencodeCliPath.label')}
              <SettingInfoIcon text={t('settings.basic.opencodeCliPath.hint')} />
            </span>
          </div>
          <div className={styles.settingRowControl}>
            <div className={styles.compactInputGroup}>
              <input
                type="text"
                className={styles.compactPathInput}
                placeholder={t('settings.basic.opencodeCliPath.placeholder')}
                value={opencodeCliPath}
                onChange={(e) => onOpencodeCliPathChange(e.target.value)}
              />
              <button
                type="button"
                className={styles.compactSaveBtn}
                onClick={onSaveOpencodeCliPath}
                disabled={savingOpencodeCliPath}
              >
                {savingOpencodeCliPath && (
                  <CodiconSvg name="loading" spin className="codicon codicon-loading" />
                )}
                {t('common.save')}
              </button>
            </div>
          </div>
        </div>

        {/* Working directory */}
        <div className={styles.settingRow}>
          <div className={styles.settingRowMeta}>
            <span className={styles.settingRowLabel}>
              {t('settings.basic.workingDirectory.label')}
              <SettingInfoIcon text={t('settings.basic.workingDirectory.hint')} />
            </span>
          </div>
          <div className={styles.settingRowControl}>
            <div className={styles.compactInputGroup}>
              <input
                type="text"
                className={styles.compactPathInput}
                placeholder={t('settings.basic.workingDirectory.placeholder')}
                value={workingDirectory}
                onChange={(e) => onWorkingDirectoryChange(e.target.value)}
              />
              <button
                type="button"
                className={styles.compactSaveBtn}
                onClick={onSaveWorkingDirectory}
                disabled={savingWorkingDirectory}
              >
                {savingWorkingDirectory && (
                  <CodiconSvg name="loading" spin className="codicon codicon-loading" />
                )}
                {t('common.save')}
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
};

export default EnvironmentTab;

import '@fontsource-variable/inter';
import '@fontsource-variable/jetbrains-mono';
import { StyleProvider } from '@ant-design/cssinjs';
import { App as AntdApp, ConfigProvider, theme as antdTheme } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { isTauriRuntime } from './api/opspilotApi';
import App from './App';
import './styles/theme.css';
import { registerSW } from 'virtual:pwa-register';

if (import.meta.env.PROD && 'serviceWorker' in navigator) {
  if (isTauriRuntime()) {
    // 桌面端静态资源随安装包本地内嵌；主动注销历史残留 PWA Service Worker，防止升级后仍命中旧缓存界面
    void (async () => {
      try {
        const regs = await navigator.serviceWorker.getRegistrations();
        const hadSw = regs.length > 0 || Boolean(navigator.serviceWorker.controller);
        await Promise.all(regs.map((r) => r.unregister()));
        if ('caches' in window) {
          const keys = await caches.keys();
          await Promise.all(keys.map((k) => caches.delete(k)));
        }
        if (hadSw && !window.sessionStorage.getItem('opspilot_sw_purged')) {
          window.sessionStorage.setItem('opspilot_sw_purged', '1');
          window.location.reload();
        }
      } catch {
        // ignore
      }
    })();
  } else {
    registerSW({ immediate: true });
  }
}

const opsPilotTheme = {
  algorithm: antdTheme.darkAlgorithm,
  token: {
    /* Graphite v4 · Linear / Vercel style surface ladder + restrained volt accent */
    colorPrimary: '#C8F751',
    colorInfo: '#C8F751',
    colorSuccess: '#3FCF8E',
    colorWarning: '#F5A524',
    colorError: '#F2583E',
    colorBgBase: '#09090B',
    colorBgContainer: '#111114',
    colorBgElevated: '#16161A',
    colorBgLayout: '#09090B',
    colorBorder: 'rgba(255, 255, 255, 0.10)',
    colorBorderSecondary: 'rgba(255, 255, 255, 0.065)',
    colorText: '#EDEDEF',
    colorTextSecondary: '#B4B4BC',
    colorTextTertiary: '#8A8A93',
    colorTextQuaternary: '#62626B',
    /* Radius: panel 12px / control 8px / chip 6px */
    borderRadius: 8,
    borderRadiusLG: 12,
    borderRadiusSM: 6,
    borderRadiusXS: 6,
    boxShadow: 'inset 0 1px 0 rgba(255, 255, 255, 0.05)',
    boxShadowSecondary: '0 0 0 1px rgba(255, 255, 255, 0.06), 0 18px 48px -12px rgba(0, 0, 0, 0.8)',
    fontFamily:
      '"Inter Variable", "PingFang SC", "Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans SC", system-ui, sans-serif',
    fontFamilyCode: '"JetBrains Mono Variable", "Cascadia Code", Consolas, monospace',
    fontSize: 14,
    controlHeight: 32,
    lineWidthFocus: 2,
    controlHeightSM: 28,
    controlHeightLG: 36,
  },
  components: {
    Button: {
      primaryColor: '#0B0D06',
      colorPrimaryHover: '#D4FA6E',
      colorPrimaryActive: '#B3E13E',
      fontWeight: 500,
      defaultBg: 'transparent',
      defaultBorderColor: 'rgba(255, 255, 255, 0.10)',
      defaultColor: '#B4B4BC',
      defaultHoverBg: '#1C1C21',
      defaultHoverBorderColor: 'rgba(255, 255, 255, 0.16)',
      defaultHoverColor: '#EDEDEF',
      defaultGhostColor: '#B4B4BC',
      defaultGhostBorderColor: 'rgba(255, 255, 255, 0.18)',
      textHoverBg: 'rgba(255, 255, 255, 0.06)',
      colorText: '#B4B4BC',
      colorLink: '#C8F751',
      colorLinkHover: '#D4FA6E',
      colorLinkActive: '#B3E13E',
      primaryShadow: 'none',
      dangerShadow: 'none',
      defaultShadow: 'none',
      borderRadius: 8,
      borderRadiusSM: 6,
      borderRadiusLG: 8,
    },
    Card: {
      colorBgContainer: '#111114',
      colorBorderSecondary: 'rgba(255, 255, 255, 0.065)',
      borderRadiusLG: 12,
      paddingLG: 16,
    },
    Table: {
      colorBgContainer: '#111114',
      headerBg: '#111114',
      headerColor: '#8A8A93',
      headerSplitColor: 'transparent',
      rowHoverBg: '#202026',
      borderColor: 'rgba(255, 255, 255, 0.065)',
      cellPaddingBlock: 12,
      cellPaddingInline: 14,
      borderRadius: 12,
    },
    Input: {
      colorBgContainer: '#0C0C0F',
      activeBorderColor: '#C8F751',
      hoverBorderColor: 'rgba(255, 255, 255, 0.16)',
      activeShadow: '0 0 0 3px rgba(200, 247, 81, 0.12)',
      borderRadius: 8,
      borderRadiusSM: 6,
    },
    Select: {
      colorBgContainer: '#0C0C0F',
      colorBgElevated: '#16161A',
      optionSelectedBg: 'rgba(255, 255, 255, 0.06)',
      optionSelectedColor: '#EDEDEF',
      optionActiveBg: '#202026',
      borderRadius: 8,
      borderRadiusSM: 6,
    },
    InputNumber: {
      colorBgContainer: '#0C0C0F',
      activeBorderColor: '#C8F751',
      hoverBorderColor: 'rgba(255, 255, 255, 0.16)',
      activeShadow: '0 0 0 3px rgba(200, 247, 81, 0.12)',
      borderRadius: 8,
    },
    Tabs: {
      itemColor: '#8A8A93',
      itemSelectedColor: '#EDEDEF',
      itemHoverColor: '#EDEDEF',
      inkBarColor: '#C8F751',
      horizontalMargin: '0',
    },
    Tag: {
      borderRadiusSM: 6,
    },
    Modal: {
      contentBg: '#111114',
      headerBg: '#111114',
      footerBg: '#111114',
      borderRadiusLG: 12,
    },
    Popover: {
      colorBgElevated: '#16161A',
      borderRadiusLG: 12,
    },
    Popconfirm: {
      colorBgElevated: '#16161A',
    },
    Dropdown: {
      colorBgElevated: '#16161A',
      controlItemBgHover: '#202026',
      borderRadiusLG: 12,
      borderRadiusSM: 6,
    },
    Switch: {
      colorPrimary: '#C8F751',
      colorPrimaryHover: '#D4FA6E',
    },
  },
};

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <StyleProvider layer>
      <ConfigProvider locale={zhCN} theme={opsPilotTheme}>
        <AntdApp>
          <App />
        </AntdApp>
      </ConfigProvider>
    </StyleProvider>
  </StrictMode>,
);

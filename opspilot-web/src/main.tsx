import '@fontsource-variable/space-grotesk';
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
    /* Tactical Obsidian · 战术黑曜令牌 */
    colorPrimary: '#C8F751',
    colorInfo: '#C8F751',
    colorSuccess: '#59E3A1',
    colorWarning: '#FFB224',
    colorError: '#FF5B33',
    colorBgBase: '#07080A',
    colorBgContainer: '#0D0F12',
    colorBgElevated: '#12151A',
    colorBgLayout: '#07080A',
    colorBorder: 'rgba(255, 255, 255, 0.12)',
    colorBorderSecondary: 'rgba(255, 255, 255, 0.07)',
    colorText: '#F4F2EC',
    colorTextSecondary: '#C9CAC4',
    colorTextTertiary: '#8E918C',
    colorTextQuaternary: '#5C615F',
    /* 两档圆角：面板 14px、控件 10px */
    borderRadius: 10,
    borderRadiusLG: 14,
    borderRadiusSM: 6,
    borderRadiusXS: 6,
    boxShadow: 'inset 0 1px 0 rgba(255, 255, 255, 0.05)',
    boxShadowSecondary: '0 14px 36px rgba(0, 0, 0, 0.56)',
    fontFamily:
      '"Space Grotesk Variable", "HarmonyOS Sans SC", "PingFang SC", "Microsoft YaHei", sans-serif',
    fontFamilyCode: '"JetBrains Mono Variable", "Cascadia Code", Consolas, monospace',
    fontSize: 14,
    controlHeight: 32,
    controlHeightSM: 28,
    controlHeightLG: 36,
  },
  components: {
    Button: {
      primaryColor: '#0A0C07',
      colorPrimaryHover: '#D7FA7A',
      colorPrimaryActive: '#B3E13E',
      fontWeight: 600,
      defaultBg: 'transparent',
      defaultBorderColor: 'rgba(255, 255, 255, 0.12)',
      defaultColor: '#C9CAC4',
      defaultHoverBg: '#171B21',
      defaultHoverBorderColor: 'rgba(255, 255, 255, 0.22)',
      defaultHoverColor: '#F4F2EC',
      defaultGhostColor: '#C9CAC4',
      defaultGhostBorderColor: 'rgba(255, 255, 255, 0.18)',
      textHoverBg: 'rgba(255, 255, 255, 0.06)',
      colorText: '#C9CAC4',
      colorLink: '#C8F751',
      colorLinkHover: '#D7FA7A',
      colorLinkActive: '#B3E13E',
      primaryShadow: 'none',
      dangerShadow: 'none',
      defaultShadow: 'none',
      borderRadius: 10,
      borderRadiusSM: 10,
      borderRadiusLG: 10,
    },
    Card: {
      colorBgContainer: '#0D0F12',
      colorBorderSecondary: 'rgba(255, 255, 255, 0.07)',
      borderRadiusLG: 14,
      paddingLG: 16,
    },
    Table: {
      colorBgContainer: '#0D0F12',
      headerBg: '#12151A',
      headerColor: '#8E918C',
      headerSplitColor: 'transparent',
      rowHoverBg: '#1C2129',
      borderColor: 'rgba(255, 255, 255, 0.07)',
      cellPaddingBlock: 12,
      cellPaddingInline: 14,
      borderRadius: 14,
    },
    Input: {
      colorBgContainer: '#08090B',
      activeBorderColor: '#C8F751',
      hoverBorderColor: 'rgba(255, 255, 255, 0.22)',
      activeShadow: '0 0 0 3px rgba(200, 247, 81, 0.16)',
      borderRadius: 10,
      borderRadiusSM: 10,
    },
    Select: {
      colorBgContainer: '#08090B',
      colorBgElevated: '#12151A',
      optionSelectedBg: 'rgba(200, 247, 81, 0.10)',
      optionSelectedColor: '#C8F751',
      optionActiveBg: '#1C2129',
      borderRadius: 10,
      borderRadiusSM: 10,
    },
    InputNumber: {
      colorBgContainer: '#08090B',
      activeBorderColor: '#C8F751',
      hoverBorderColor: 'rgba(255, 255, 255, 0.22)',
      activeShadow: '0 0 0 3px rgba(200, 247, 81, 0.16)',
      borderRadius: 10,
    },
    Tabs: {
      itemColor: '#8E918C',
      itemSelectedColor: '#C8F751',
      itemHoverColor: '#F4F2EC',
      inkBarColor: '#C8F751',
      horizontalMargin: '0',
    },
    Tag: {
      borderRadiusSM: 6,
    },
    Modal: {
      contentBg: '#0D0F12',
      headerBg: '#12151A',
      footerBg: '#12151A',
      borderRadiusLG: 14,
    },
    Popover: {
      colorBgElevated: '#12151A',
      borderRadiusLG: 14,
    },
    Popconfirm: {
      colorBgElevated: '#12151A',
    },
    Dropdown: {
      colorBgElevated: '#12151A',
      controlItemBgHover: '#1C2129',
      borderRadiusLG: 14,
      borderRadiusSM: 10,
    },
    Switch: {
      colorPrimary: '#C8F751',
      colorPrimaryHover: '#D7FA7A',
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

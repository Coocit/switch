// 站点上下文：加载当前用户可访问的站点，维护顶栏“站点切换”的选中项（跨站“全部站点”仅全局角色可选）。

import { createContext, useCallback, useContext, useMemo, useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { api } from '../shared/api/http';
import type { PageResult, SiteView } from '../shared/api/types';
import { useAuth } from '../shared/auth/AuthContext';

const SITE_STORAGE_KEY = 'netops.siteId';
/** 本地存储中表示“全部站点”的哨兵值。 */
export const ALL_SITES = '__all__';

function readStoredSite(): string {
  try {
    return window.localStorage.getItem(SITE_STORAGE_KEY) ?? '';
  } catch {
    return '';
  }
}

export interface SiteContextValue {
  sites: SiteView[];
  loading: boolean;
  error: unknown;
  /** 当前站点 ID；null 表示“全部站点”（仅 allSites 用户）。 */
  selectedSiteId: string | null;
  selectedSite: SiteView | null;
  setSelectedSiteId: (id: string | null) => void;
  reload: () => void;
}

const SiteContext = createContext<SiteContextValue | null>(null);

export function SiteProvider({ children }: { children: ReactNode }) {
  const { user } = useAuth();
  const [stored, setStored] = useState<string>(() => readStoredSite());

  const sitesQuery = useQuery({
    queryKey: ['sites'],
    queryFn: () => api.get<PageResult<SiteView>>('/api/v1/sites', { size: 200 }),
  });
  const sites = useMemo(() => sitesQuery.data?.items ?? [], [sitesQuery.data]);

  const selectedSiteId = useMemo<string | null>(() => {
    if (sites.length === 0) {
      return null;
    }
    if (stored === ALL_SITES) {
      return user?.allSites ? null : sites[0].id;
    }
    if (stored && sites.some((s) => s.id === stored)) {
      return stored;
    }
    return sites[0].id;
  }, [stored, sites, user]);

  const selectedSite = useMemo(
    () => sites.find((s) => s.id === selectedSiteId) ?? null,
    [sites, selectedSiteId],
  );

  const setSelectedSiteId = useCallback((id: string | null) => {
    const value = id === null ? ALL_SITES : id;
    setStored(value);
    try {
      window.localStorage.setItem(SITE_STORAGE_KEY, value);
    } catch {
      // 忽略本地存储不可用
    }
  }, []);

  const reload = useCallback(() => {
    void sitesQuery.refetch();
  }, [sitesQuery]);

  const value = useMemo<SiteContextValue>(
    () => ({
      sites,
      loading: sitesQuery.isLoading,
      error: sitesQuery.error,
      selectedSiteId,
      selectedSite,
      setSelectedSiteId,
      reload,
    }),
    [sites, sitesQuery.isLoading, sitesQuery.error, selectedSiteId, selectedSite, setSelectedSiteId, reload],
  );

  return <SiteContext.Provider value={value}>{children}</SiteContext.Provider>;
}

export function useSite(): SiteContextValue {
  const ctx = useContext(SiteContext);
  if (!ctx) {
    throw new Error('useSite 必须在 SiteProvider 内使用');
  }
  return ctx;
}

import { useEffect, useId, useState } from "react";
import { useTranslation } from "react-i18next";
import Copy from "lucide-react/dist/esm/icons/copy";
import KeyRound from "lucide-react/dist/esm/icons/key-round";
import { SettingsCard, SettingsRow, SettingsSectionLabel } from "@/components/application/settings/settings-rows";
import { Button } from "@/components/base/buttons/button";
import { PillTab, PillTabList } from "@/components/base/tabs/pill-tab";
import { ConfirmDialog } from "@/components/dialogs";
import { CLI_DISPLAY_NAMES } from "@/components/foundations/icons/engine-brands";
import { EngineIcon } from "@/components/foundations/icons/engine-icon";
import { copyText } from "@/lib/clipboard";
import {
  ipc, LOCAL_TASK_ENGINES, type LocalTaskEngine, type LocalTaskHttpCredential, type LocalTaskMcpConfig, type LocalTaskMcpPolicy,
  type LocalTaskMcpSettings, type Workspace,
} from "@/lib/ipc";
import { LocalTaskHttpSection, LocalTaskSkillSection } from "./LocalTaskHttpSection";

const LOCAL_CHANNEL = "__local_settings_json__";
const TEXT_FIELD = "w-full rounded-lg border border-separator-border bg-background-primary-default px-2.5 py-1.5 text-body-2-regular text-text-primary";
const tabs = ["httpTab", "skillTab", "stdioTab", "permissionsTab"] as const;

function operationError(reason: unknown): string {
  return String(reason).match(/\b(?:TASK_[A-Z_]+|WORKSPACE_[A-Z_]+|INVALID_TASK_POLICY)\b/)?.[0] ?? "saveError";
}

interface PolicyDraft {
  allWorkspaces: boolean;
  workspaceIds: string[];
  engines: Partial<Record<LocalTaskEngine, Record<string, string>>>;
}

function createDraft(policy: LocalTaskMcpPolicy | null): PolicyDraft {
  return {
    allWorkspaces: policy?.allWorkspaces ?? true,
    workspaceIds: policy?.workspaceIds ?? [],
    engines: Object.fromEntries(Object.entries(policy?.engines ?? {}).map(([engine, channels]) => [
      engine, Object.fromEntries(Object.entries(channels).map(([channel, models]) => [channel, models.join("\n")])),
    ])),
  };
}

function buildPolicy(draft: PolicyDraft): LocalTaskMcpPolicy {
  return {
    ...draft,
    engines: Object.fromEntries(Object.entries(draft.engines).map(([engine, channels]) => [
      engine, Object.fromEntries(Object.entries(channels).map(([channel, text]) => [
        channel, [...new Set(text.split(/\r?\n/).map((model) => model.trim()).filter(Boolean))],
      ])),
    ])),
  };
}

interface EnginePolicyEditorProps {
  engine: LocalTaskEngine;
  channels: Record<string, string> | undefined;
  options: Array<{ id: string; name: string }>;
  onChange: (channels?: Record<string, string>) => void;
}

function EnginePolicyEditor({ engine, channels, options, onChange }: EnginePolicyEditorProps) {
  const { t } = useTranslation();
  const [newChannel, setNewChannel] = useState("");
  const canAddProvider = engine === "omp" || engine === "pi" || engine === "opencode";
  const channelOptions = new Map([[LOCAL_CHANNEL, t("localMcp.localChannel")], ...options.map(({ id, name }) => [id, name] as const)]);
  for (const id of Object.keys(channels ?? {})) if (!channelOptions.has(id)) channelOptions.set(id, id);
  const typedChannel = newChannel.trim();
  const addProvider = () => {
    if (!channels || !typedChannel || channelOptions.has(typedChannel)) return;
    onChange({ ...channels, [typedChannel]: "" });
    setNewChannel("");
  };

  return (
    <div className="space-y-2 border-b border-separator-border py-3 pr-3 last:border-0">
      <label className="flex w-fit items-center gap-2 text-body-medium text-text-primary">
        <input type="checkbox" checked={Boolean(channels)} onChange={(event) => onChange(event.target.checked ? { [LOCAL_CHANNEL]: "" } : undefined)} />
        <EngineIcon engine={engine} size={16} /> {CLI_DISPLAY_NAMES[engine]}
      </label>
      {channels && <div className="space-y-2 pl-5">
        {[...channelOptions].map(([id, name]) => {
          const enabled = Object.hasOwn(channels, id);
          return (
            <div key={id} className="rounded-lg bg-background-secondary-default px-3 py-2">
              <label className="flex items-center gap-2 text-body-2-medium text-text-primary">
                <input type="checkbox" checked={enabled} onChange={(event) => {
                  const next = { ...channels };
                  if (event.target.checked) next[id] = "";
                  else delete next[id];
                  onChange(next);
                }} />
                <span className="min-w-0 break-all">{name} {id !== LOCAL_CHANNEL && name !== id && <code className="text-text-secondary">{id}</code>}</span>
              </label>
              {enabled && <label className="mt-2 block space-y-1 text-caption-1 text-text-secondary">
                <span>{t("localMcp.models")}</span>
                <textarea className={`${TEXT_FIELD} font-mono`} rows={2} value={channels[id]} spellCheck={false}
                  placeholder={t(canAddProvider ? "localMcp.nativeModelPlaceholder" : "localMcp.modelPlaceholder")}
                  onChange={(event) => onChange({ ...channels, [id]: event.target.value })} />
              </label>}
            </div>
          );
        })}
        {canAddProvider && <div className="flex gap-2">
          <input className={TEXT_FIELD} value={newChannel} maxLength={128} aria-label={t("localMcp.nativeChannel")}
            placeholder={t("localMcp.nativeChannel")} onChange={(event) => setNewChannel(event.target.value)} />
          <Button size="small" variant="secondary" onClick={addProvider} disabled={!typedChannel || channelOptions.has(typedChannel)}>
            {t("localMcp.addChannel")}
          </Button>
        </div>}
      </div>}
    </div>
  );
}

export function LocalTaskMcpSection() {
  const { t } = useTranslation();
  const stdioTestFeedbackId = useId();
  const [tab, setTab] = useState<(typeof tabs)[number]>("httpTab");
  const [settings, setSettings] = useState<LocalTaskMcpSettings | null>(null);
  const [draft, setDraft] = useState<PolicyDraft>(createDraft(null));
  const [workspaces, setWorkspaces] = useState<Workspace[] | null>(null);
  const [settingsLoadFailed, setSettingsLoadFailed] = useState(false);
  const [workspaceLoadFailed, setWorkspaceLoadFailed] = useState(false);
  const [httpCredentials, setHttpCredentials] = useState<Record<string, LocalTaskHttpCredential>>({});
  const [generated, setGenerated] = useState<LocalTaskMcpConfig | null>(null);
  const [showKey, setShowKey] = useState(false);
  const [stdioTestToken, setStdioTestToken] = useState("");
  const [stdioTestFeedback, setStdioTestFeedback] = useState<{ message: string; failed: boolean } | null>(null);
  const [busy, setBusy] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");
  const [statusRefreshFailed, setStatusRefreshFailed] = useState(false);
  const [feedbackTab, setFeedbackTab] = useState<"stdioTab" | "permissionsTab">("stdioTab");
  const [confirm, setConfirm] = useState<"rotate" | "disable" | null>(null);

  useEffect(() => {
    let current = true;
    void ipc.localTasksMcpSettings().then((info) => {
      if (!current) return;
      setSettings(info);
      const draft = createDraft(info.policy);
      setDraft({ ...draft, workspaceIds: draft.workspaceIds.filter((id) => info.workspaceIds.includes(id)) });
    }).catch(() => { if (current) setSettingsLoadFailed(true); });
    void ipc.listWorkspaces().then((entries) => { if (current) setWorkspaces(entries); })
      .catch(() => { if (current) setWorkspaceLoadFailed(true); });
    return () => { current = false; };
  }, []);

  function edit(next: PolicyDraft) {
    setDraft(next);
    setDirty(true);
    setNotice("");
  }

  function rememberHttpCredential(id: string, credential: LocalTaskHttpCredential | null) {
    setHttpCredentials((current) => {
      const next = { ...current };
      delete next[id];
      if (credential) next[id] = credential;
      return next;
    });
  }

  async function update(action: "save" | "rotate" | "disable") {
    if (busy) return;
    setBusy(true);
    setConfirm(null);
    setError("");
    setNotice("");
    setStatusRefreshFailed(false);
    setFeedbackTab(action === "save" ? "permissionsTab" : "stdioTab");
    setStdioTestFeedback(null);
    try {
      if (action === "save") {
        const policy = buildPolicy(draft);
        await ipc.localTasksMcpSave(policy);
        setSettings((current) => current && { ...current, policy });
        setDirty(false);
      } else if (action === "rotate") {
        setGenerated(await ipc.localTasksMcpRotate());
        setShowKey(false);
        setStdioTestToken("");
        setSettings((current) => current && { ...current, fingerprint: null, legacyEnabled: false });
      } else {
        await ipc.localTasksMcpDisable();
        setGenerated(null);
        setShowKey(false);
        setStdioTestToken("");
        setSettings((current) => current && { ...current, fingerprint: null, legacyEnabled: false });
      }
      setNotice(action === "save" ? "saved" : action === "rotate" ? "generated" : "disabled");
      try { setSettings(await ipc.localTasksMcpSettings()); }
      catch { setStatusRefreshFailed(true); }
    } catch (reason) {
      setError(operationError(reason));
    } finally {
      setBusy(false);
    }
  }

  async function copy(value: string, message: string) {
    const copied = await copyText(value);
    setFeedbackTab("stdioTab");
    setNotice(copied ? message : "");
    setError(copied ? "" : "copyError");
  }

  async function testStdioConnection(credential: string) {
    if (busy) return;
    setBusy(true);
    setStdioTestFeedback(null);
    try {
      await ipc.localTasksMcpTest(credential);
      setStdioTestToken("");
      setStdioTestFeedback({ message: "stdioTestPassed", failed: false });
    } catch (reason) {
      const error = operationError(reason);
      setStdioTestFeedback({ message: error === "TASK_UNAUTHORIZED" ? "stdioAuthFailed" : error, failed: true });
    } finally {
      setBusy(false);
    }
  }

  const readyToSave = (draft.allWorkspaces || draft.workspaceIds.length > 0) &&
    Object.values(draft.engines).length > 0 && Object.values(draft.engines).every((channels) => Object.keys(channels).length > 0);
  const token = generated?.mcpServers["ccgui-tasks"].env.CCGUI_TASK_TOKEN;
  const testingStdioToken = stdioTestToken.trim() || token || "";
  const hasKey = Boolean(token || settings?.fingerprint || settings?.legacyEnabled);
  const keyStatus = settings?.fingerprint ? t("localMcp.activeKey", { id: settings.fingerprint })
    : t(token ? "localMcp.activeKeyWithoutFingerprint" : settings?.legacyEnabled ? "localMcp.legacyKey" : "localMcp.noKey");
  const stdioTemplate = settings?.helper && settings.pipeId ? {
    mcpServers: { "ccgui-tasks": { command: settings.helper,
      env: { CCGUI_TASK_PIPE_ID: settings.pipeId, CCGUI_TASK_TOKEN: "<CCGUI_TASK_TOKEN>" } } },
  } : null;

  function selectTab(next: (typeof tabs)[number]) {
    if (next === tab) return;
    setTab(next);
    setShowKey(false);
    setStdioTestToken("");
    setStdioTestFeedback(null);
    setNotice("");
    setError("");
  }

  const feedback = tab === feedbackTab && <>
    {notice && <span role="status" className="text-body-2-regular text-text-secondary">{t(`localMcp.${notice}`)}</span>}
    {error && <span role="alert" className="text-body-2-regular text-text-error-primary">
      {t(`localMcp.${tab === "stdioTab" && error === "TASK_UNAUTHORIZED" ? "stdioAuthFailed" : error}`, { defaultValue: t("localMcp.saveError") })}
    </span>}
    {statusRefreshFailed && <span role="alert" className="text-body-2-regular text-text-error-primary">{t("localMcp.statusRefreshError")}</span>}
  </>;
  const canEditPermissions = Boolean(settings && workspaces);
  const unavailable = (tab === "stdioTab" && !settings) || (tab === "permissionsTab" && !canEditPermissions);
  const loadFailed = settingsLoadFailed || (tab === "permissionsTab" && workspaceLoadFailed);

  return (
    <div className="flex w-full flex-col gap-3">
      <p className="px-3 text-body-2-regular text-text-secondary">{t("localMcp.description")}</p>
      <PillTabList className="w-fit flex-wrap" role="group" aria-label={t("settings.localTaskMcp")}>
        {tabs.map((entry) => <PillTab key={entry} isSelected={tab === entry} onSelect={() => selectTab(entry)}>
          {t(`localMcp.${entry}`)}
        </PillTab>)}
      </PillTabList>
      {tab === "httpTab" && <LocalTaskHttpSection scopeSaved={Boolean(settings?.policy) && !dirty}
        onPermissions={() => selectTab("permissionsTab")} credentials={httpCredentials} onCredentialChange={rememberHttpCredential} />}
      {tab === "skillTab" && <LocalTaskSkillSection />}
      {unavailable && <p className="px-3 text-body-2-regular text-text-secondary" role={loadFailed ? "alert" : undefined}>
        {t(loadFailed ? "localMcp.loadError" : "common.loading")}
      </p>}
      {tab === "stdioTab" && settings && <>
      <p className="px-3 text-body-2-regular text-text-secondary">{t("localMcp.stdioHelp")}</p>
      <SettingsSectionLabel>{t("localMcp.connection")}</SettingsSectionLabel>
      <SettingsCard>
        <SettingsRow label={t("localMcp.address")}><code className="max-w-[23rem] select-text break-all text-caption-1">{settings.address ?? t("localMcp.notAvailable")}</code></SettingsRow>
        <SettingsRow label={t("localMcp.transport")}><span className="text-body-2-regular">{t("localMcp.stdio")}</span></SettingsRow>
        <SettingsRow label={t("localMcp.helper")}><code className="max-w-[23rem] select-text break-all text-caption-1">{settings.helper ?? t("localMcp.notAvailable")}</code></SettingsRow>
        <div role="group" aria-label={t("localMcp.credential")}>
          <SettingsRow label={t("localMcp.credential")} description={t(hasKey && !token ? "localMcp.stdioStoredKeyHelp" : "localMcp.credentialDescription")}>
            <span className="rounded-full bg-background-secondary-default px-2 py-1 text-caption-1">{keyStatus}</span>
          </SettingsRow>
          {token && <div className="flex flex-wrap items-center gap-2 py-2 pr-3">
            <input className={`${TEXT_FIELD} min-w-28 flex-1 font-mono`} aria-label={t("localMcp.credential")} type={showKey ? "text" : "password"}
              value={token} readOnly autoComplete="off" spellCheck={false} />
            <Button size="small" variant="ghost" onClick={() => setShowKey(!showKey)}>{t(showKey ? "localMcp.hideKey" : "localMcp.showKey")}</Button>
            <Button size="small" variant="secondary" disabled={busy} onClick={() => void copy(token, "keyCopied")}>{t("localMcp.copyKey")}</Button>
          </div>}
          <div className="flex flex-wrap items-center gap-2 py-3 pr-3">
            {generated && <Button size="small" leadingIcon={Copy} onClick={() => void copy(JSON.stringify(generated, null, 2), "copied")}
              disabled={busy}>{t("localMcp.copyConfig")}</Button>}
            <Button size="small" variant={generated ? "secondary" : "primary"} leadingIcon={KeyRound} onClick={() => setConfirm("rotate")}
              disabled={busy || dirty || !settings.policy || Boolean(settings.serviceError)}>
              {t(hasKey ? "localMcp.rotate" : "localMcp.generate")}
            </Button>
            {stdioTemplate && <Button size="small" variant="ghost" leadingIcon={Copy} disabled={busy}
              onClick={() => void copy(JSON.stringify(stdioTemplate, null, 2), "stdioTemplateCopied")}>{t("localMcp.copyTemplate")}</Button>}
            {hasKey && <Button size="small" variant="ghost" onClick={() => setConfirm("disable")} disabled={busy}>{t("localMcp.disable")}</Button>}
            {(!settings.policy || dirty) && <Button size="small" variant="ghost" onClick={() => selectTab("permissionsTab")}>
              {t("localMcp.httpScopeRequired")}
            </Button>}
          </div>
          {(notice || error || statusRefreshFailed) && <div className="flex flex-wrap gap-2 pb-2 pr-3">{feedback}</div>}
          {settings.serviceError && <p role="alert" className="pb-2 pr-3 text-body-2-regular text-text-error-primary">
            {t(`localMcp.${settings.serviceError}`, { defaultValue: t("localMcp.notAvailable") })}
          </p>}
          {stdioTemplate && <p className="pb-3 pr-3 text-body-2-regular text-text-secondary">{t("localMcp.stdioTemplateHelp")}</p>}
          <div role="group" aria-label={t("localMcp.testConnection")} className="border-t border-separator-border pt-2 pr-3 pb-3">
            <div className="flex flex-wrap items-center gap-2">
              <input className={`${TEXT_FIELD} min-w-40 flex-1 font-mono`} aria-label={t("localMcp.stdioTestToken")}
                placeholder={t(token ? "localMcp.testIssuedToken" : "localMcp.stdioTestToken")}
                type="password" value={stdioTestToken} autoComplete="off" spellCheck={false} disabled={busy || Boolean(settings.serviceError)}
                aria-invalid={stdioTestFeedback?.message === "stdioAuthFailed"}
                aria-describedby={stdioTestFeedback ? stdioTestFeedbackId : undefined}
                onChange={(event) => { setStdioTestToken(event.target.value); setStdioTestFeedback(null); }} />
              <Button size="small" variant="secondary" disabled={!testingStdioToken || busy || Boolean(settings.serviceError)}
                onClick={() => void testStdioConnection(testingStdioToken)}>{t("localMcp.testConnection")}</Button>
            </div>
            {stdioTestFeedback && <p id={stdioTestFeedbackId} role={stdioTestFeedback.failed ? "alert" : "status"}
              className={`mt-2 text-body-2-regular ${stdioTestFeedback.failed ? "text-text-error-primary" : "text-text-secondary"}`}>
              {t(`localMcp.${stdioTestFeedback.message}`, { defaultValue: t("localMcp.saveError") })}
            </p>}
          </div>
        </div>
      </SettingsCard>
      </>}
      {tab === "permissionsTab" && settings && workspaces && <>
      <SettingsSectionLabel>{t("localMcp.workspaceScope")}</SettingsSectionLabel>
      <SettingsCard>
        <fieldset disabled={busy} className="space-y-2 py-3 pr-3 text-body-2-regular text-text-primary">
          {[true, false].map((allWorkspaces) => (
            <label key={String(allWorkspaces)} className="flex w-fit items-center gap-2">
              <input type="radio" name="mcp-workspace-scope" checked={draft.allWorkspaces === allWorkspaces}
                onChange={() => edit({ ...draft, allWorkspaces })} />
              {t(allWorkspaces ? "localMcp.allWorkspaces" : "localMcp.selectedWorkspaces")}
            </label>
          ))}
          {!draft.allWorkspaces && <div className="max-h-44 space-y-1 overflow-auto pl-4">
            {workspaces.filter((item) => settings.workspaceIds.includes(item.id)).map((item) => (
              <label key={item.id} className="flex items-start gap-2 rounded-lg px-2 py-1 hover:bg-background-secondary-hover">
                <input className="mt-1" type="checkbox" checked={draft.workspaceIds.includes(item.id)}
                  onChange={(event) => edit({ ...draft, workspaceIds: event.target.checked
                    ? [...draft.workspaceIds, item.id] : draft.workspaceIds.filter((id) => id !== item.id) })} />
                <span className="min-w-0">{item.name}<code className="block break-all text-caption-1 text-text-secondary">{item.path}</code></span>
              </label>
            ))}
          </div>}
        </fieldset>
      </SettingsCard>
      <SettingsSectionLabel>{t("localMcp.engines")}</SettingsSectionLabel>
      <SettingsCard>
        <fieldset disabled={busy}>
          {LOCAL_TASK_ENGINES.map((engine) => <EnginePolicyEditor key={engine} engine={engine} channels={draft.engines[engine]}
            options={settings.channels[engine] ?? []} onChange={(channels) => {
              const engines = { ...draft.engines };
              if (channels) engines[engine] = channels;
              else delete engines[engine];
              edit({ ...draft, engines });
            }} />)}
        </fieldset>
      </SettingsCard>
      <p className="px-3 text-caption-1 text-text-secondary">{t("localMcp.permissionHelp")}</p>
      <div className="flex flex-wrap items-center gap-2 px-3">
        <Button size="small" onClick={() => void update("save")} disabled={busy || !readyToSave || !dirty}>{t("localMcp.save")}</Button>
        {feedback}
      </div>
      </>}
      {confirm && <ConfirmDialog danger={confirm === "disable"} label={t(confirm === "disable" ? "localMcp.disable" : "localMcp.credential")}
        message={t(confirm === "disable" ? "localMcp.confirmDisable" : hasKey ? "localMcp.confirmRotate" : "localMcp.confirmGenerate")}
        onConfirm={() => void update(confirm)} onCancel={() => setConfirm(null)} />}
    </div>
  );
}

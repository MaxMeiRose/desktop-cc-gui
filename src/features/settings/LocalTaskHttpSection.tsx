import { useEffect, useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { SettingsCard, SettingsRow, SettingsSectionLabel } from "@/components/application/settings/settings-rows";
import { Button } from "@/components/base/buttons/button";
import { ConfirmDialog } from "@/components/dialogs";
import { copyText } from "@/lib/clipboard";
import { ipc, type LocalTaskHttpClient, type LocalTaskHttpCredential, type LocalTaskHttpSettings } from "@/lib/ipc";
import skill from "../../../src-tauri/resources/skills/ccgui-tasks/SKILL.md?raw";

const inputClass = "rounded-lg border border-separator-border bg-background-primary-default px-2.5 py-1.5 text-body-2-regular text-text-primary";
const buttonRow = "flex flex-wrap items-center gap-2 py-3 pr-3";
type ConfigFormat = "json" | "codex";
type FeedbackArea = "load" | "service" | "credentials" | "connection" | "test";
type Feedback = { area: FeedbackArea; message: string; failed: boolean };

interface LocalTaskHttpSectionProps {
  scopeSaved: boolean;
  onPermissions: () => void;
  credentials: Record<string, LocalTaskHttpCredential>;
  onCredentialChange: (id: string, credential: LocalTaskHttpCredential | null) => void;
}

function configText(url: string, format: ConfigFormat, token?: string): string {
  if (format === "codex") {
    const auth = token ? `http_headers = { Authorization = "Bearer ${token}" }` : 'bearer_token_env_var = "CCGUI_TASK_MCP_TOKEN"';
    return `[mcp_servers.ccgui-tasks-http]\nurl = "${url}"\n${auth}\n`;
  }
  return JSON.stringify({ mcpServers: { "ccgui-tasks": {
    type: "http", url, headers: { Authorization: `Bearer ${token ?? "<CCGUI_TASK_MCP_TOKEN>"}` },
  } } }, null, 2);
}

function errorKey(reason: unknown): string {
  return String(reason).match(/\bTASK_[A-Z_]+\b/)?.[0] ?? "saveError";
}

export function LocalTaskHttpSection({ scopeSaved, onPermissions, credentials, onCredentialChange }: LocalTaskHttpSectionProps) {
  const { t } = useTranslation();
  const testFeedbackId = useId();
  const [settings, setSettings] = useState<LocalTaskHttpSettings | null>(null);
  const [port, setPort] = useState("");
  const [enabled, setEnabled] = useState(false);
  const [clientName, setClientName] = useState("");
  const [selectedClientId, setSelectedClientId] = useState<string | null>(null);
  const [showToken, setShowToken] = useState(false);
  const [testToken, setTestToken] = useState("");
  const [format, setFormat] = useState<ConfigFormat>("json");
  const [confirm, setConfirm] = useState<{ action: "rotate" | "revoke"; client: LocalTaskHttpClient } | null>(null);
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<Feedback | null>(null);

  useEffect(() => {
    let current = true;
    void ipc.localTasksHttpSettings().then((info) => {
      if (!current) return;
      setSettings(info);
      setPort(String(info.port));
      setEnabled(info.enabled);
    }).catch(() => { if (current) setFeedback({ area: "load", message: "loadError", failed: true }); });
    return () => { current = false; };
  }, []);

  async function run(area: FeedbackArea, operation: () => Promise<string>) {
    if (busy) return;
    setBusy(true);
    setFeedback(null);
    try { setFeedback({ area, message: await operation(), failed: false }); }
    catch (reason) { setFeedback({ area, message: errorKey(reason), failed: true }); }
    finally { setBusy(false); }
  }

  async function copy(area: FeedbackArea, value: string, message = "copied") {
    const copied = await copyText(value);
    setFeedback({ area, message: copied ? message : "copyError", failed: !copied });
  }

  function renderFeedback(area: FeedbackArea) {
    if (feedback?.area !== area) return null;
    const message = area === "test" && feedback.message === "TASK_UNAUTHORIZED" ? "httpAuthFailed" : feedback.message;
    return <p id={area === "test" ? testFeedbackId : undefined} role={feedback.failed ? "alert" : "status"}
      className={`pb-3 pr-3 text-body-2-regular ${feedback.failed ? "text-text-error-primary" : "text-text-secondary"}`}>
      {t(`localMcp.${message}`, { defaultValue: t("localMcp.saveError") })}
    </p>;
  }

  async function issue(label: string, client?: LocalTaskHttpClient) {
    const credential = await ipc.localTasksHttpIssue(label, client?.id);
    setSettings((current) => current && { ...current, clients: [
      ...current.clients.filter(({ id }) => id !== credential.client.id), credential.client,
    ] });
    setClientName("");
    selectCredential(credential.client.id);
    onCredentialChange(credential.client.id, credential);
    return "httpGenerated";
  }

  function selectCredential(id: string | null) {
    setSelectedClientId(id);
    setShowToken(false);
    setTestToken("");
  }

  async function applyService(enabled: boolean, port: number, message: string) {
    const info = await ipc.localTasksHttpSet(enabled, port);
    setSettings(info);
    setPort(String(info.port));
    setEnabled(info.enabled);
    return message;
  }

  if (!settings) return <p className="px-3 text-body-2-regular text-text-secondary" role={feedback?.failed ? "alert" : undefined}>
    {t(feedback?.failed ? "localMcp.loadError" : "common.loading")}
  </p>;

  const availableCredentials = Object.values(credentials).filter(({ client }) => settings.clients.some(({ id, fingerprint }) =>
    id === client.id && fingerprint === client.fingerprint));
  const issued = availableCredentials.find(({ client }) => client.id === selectedClientId) ?? availableCredentials.at(-1) ?? null;
  const url = `http://127.0.0.1:${settings.port}/mcp`;
  const validPort = /^\d+$/.test(port) && Number(port) >= 1024 && Number(port) <= 65535;
  const needsApply = enabled !== settings.enabled || port !== String(settings.port) || (enabled && !settings.running);
  const pastedToken = testToken.trim();
  const testingToken = pastedToken ? pastedToken.replace(/^Bearer(?:\s+|$)/i, "") : issued?.token ?? "";

  return <>
    <SettingsSectionLabel>{t("localMcp.httpTab")}</SettingsSectionLabel>
    <SettingsCard>
      <SettingsRow label={t("localMcp.httpService")} description={t("localMcp.httpLocalOnly")}>
        <span className="text-body-2-medium text-text-primary">{t(settings.running ? "localMcp.httpRunning" : "localMcp.httpStopped")}</span>
      </SettingsRow>
      <div className={`${buttonRow} gap-x-4`}>
        <label className="flex items-center gap-2 text-body-2-regular text-text-primary">
          <input type="checkbox" checked={enabled} disabled={busy} onChange={(event) => setEnabled(event.target.checked)} />
          {t("localMcp.httpEnable")}
        </label>
        <label className="flex items-center gap-2 text-body-2-regular text-text-primary">
          {t("localMcp.httpPort")}
          <input className={`${inputClass} w-24`} type="text" inputMode="numeric" maxLength={5} value={port} disabled={busy}
            aria-invalid={!validPort} onChange={(event) => setPort(event.target.value)} />
        </label>
        <Button size="small" disabled={busy || !validPort || !needsApply || (enabled && !scopeSaved)}
          onClick={() => void run("service", () => applyService(enabled, Number(port), "httpApplied"))}>{t("localMcp.httpApply")}</Button>
        {(settings.enabled || settings.running) && <Button size="small" variant="secondary" disabled={busy}
          onClick={() => void run("service", () => applyService(false, settings.port, "httpStoppedNotice"))}>{t("localMcp.httpStop")}</Button>}
        {!scopeSaved && <Button size="small" variant="ghost" onClick={onPermissions}>{t("localMcp.httpScopeRequired")}</Button>}
      </div>
      {settings.error && <p className="pb-3 pr-3 text-body-2-regular text-text-error-primary" role="alert">
        {t(`localMcp.${settings.error}`, { defaultValue: t("localMcp.saveError") })}
      </p>}
      {renderFeedback("service")}
    </SettingsCard>

    <SettingsSectionLabel>{t("localMcp.httpCredential")}</SettingsSectionLabel>
    <SettingsCard>
      <div role="group" aria-label={t("localMcp.httpCredential")}>
        <p className="pt-3 pr-3 text-body-2-regular text-text-secondary">{t("localMcp.httpClientsHelp")}</p>
        {issued ? <div className="mt-3 mr-3 space-y-2 rounded-lg bg-background-secondary-default px-3 py-2">
          <p className="text-body-2-medium text-text-primary">{t("localMcp.issuedFor", { label: issued.client.label })}</p>
          <div className="flex flex-wrap items-center gap-2">
            <input className={`${inputClass} min-w-28 flex-1 font-mono`} type={showToken ? "text" : "password"}
              aria-label={t("localMcp.credential")} readOnly value={issued.token} autoComplete="off" spellCheck={false} />
            <Button size="small" variant="ghost" onClick={() => setShowToken(!showToken)}>{t(showToken ? "localMcp.hideKey" : "localMcp.showKey")}</Button>
            <Button size="small" variant="secondary" disabled={busy} onClick={() => void copy("credentials", issued.token, "keyCopied")}>{t("localMcp.copyKey")}</Button>
            <Button size="small" variant="secondary" disabled={busy} onClick={() => void copy("credentials", configText(url, format, issued.token))}>{t("localMcp.copyConfig")}</Button>
            <Button size="small" variant="secondary" disabled={busy}
              onClick={() => void copy("credentials", configText(url, "json", issued.token))}>{t("localMcp.copySkillJson")}</Button>
          </div>
        </div> : <p className="pt-2 pr-3 text-body-2-regular text-text-secondary">
          {t(settings.clients.length ? "localMcp.httpStoredTokenHelp" : "localMcp.httpNoTokenHelp")}
        </p>}
        <div className={buttonRow}>
          <input className={`${inputClass} min-w-40`} value={clientName} maxLength={60} aria-label={t("localMcp.clientName")}
            placeholder={t("localMcp.clientName")} onChange={(event) => setClientName(event.target.value)} />
          <Button size="small" disabled={!scopeSaved || !clientName.trim() || busy}
            onClick={() => void run("credentials", () => issue(clientName.trim()))}>{t("localMcp.addClient")}</Button>
        </div>
        {renderFeedback("credentials")}
        {settings.clients.map((client) => <SettingsRow key={client.id} label={client.label} description={client.fingerprint}>
          <div className="flex flex-wrap gap-2">
            {availableCredentials.some(({ client: saved }) => saved.id === client.id) && <Button size="small" variant="ghost"
              disabled={busy || issued?.client.id === client.id} onClick={() => {
                selectCredential(client.id);
                setFeedback(null);
              }}>{t("localMcp.selectClientToken")}</Button>}
            <Button size="small" variant="ghost" disabled={busy || !scopeSaved}
              onClick={() => setConfirm({ action: "rotate", client })}>{t("localMcp.rotateClient")}</Button>
            <Button size="small" variant="ghost" disabled={busy}
              onClick={() => setConfirm({ action: "revoke", client })}>{t("localMcp.revokeClient")}</Button>
          </div>
        </SettingsRow>)}
      </div>
    </SettingsCard>

    <SettingsSectionLabel>{t("localMcp.connection")}</SettingsSectionLabel>
    <SettingsCard>
      <SettingsRow label={t("localMcp.address")}>
        <code className="min-w-0 select-text break-all text-caption-1">{url}</code>
      </SettingsRow>
      <div className={buttonRow}>
        <Button size="small" variant="secondary" disabled={busy} onClick={() => void copy("connection", url, "addressCopied")}>{t("localMcp.copyAddress")}</Button>
        <select className={inputClass} aria-label={t("localMcp.configFormat")} value={format}
          onChange={(event) => setFormat(event.target.value as ConfigFormat)}>
          <option value="json">{t("localMcp.httpJson")}</option>
          <option value="codex">Codex TOML</option>
        </select>
        <Button size="small" variant="secondary" disabled={busy} onClick={() => void copy("connection", configText(url, format), "httpTemplateCopied")}>{t("localMcp.copyTemplate")}</Button>
      </div>
      {renderFeedback("connection")}
      <pre className="mb-3 mr-3 overflow-auto rounded-lg bg-background-secondary-default p-3 text-caption-1 text-text-primary">{configText(url, format)}</pre>
      <div role="group" aria-label={t("localMcp.testConnection")}>
        <div className={buttonRow}>
          {settings.running && <input className={`${inputClass} min-w-48 flex-1`} type="password" autoComplete="off"
            aria-label={t("localMcp.testToken")} placeholder={t(issued ? "localMcp.testIssuedToken" : "localMcp.testToken")} value={testToken}
            aria-invalid={feedback?.area === "test" && feedback.message === "TASK_UNAUTHORIZED"}
            aria-describedby={feedback?.area === "test" ? testFeedbackId : undefined}
            onChange={(event) => {
              setTestToken(event.target.value);
              if (feedback?.area === "test") setFeedback(null);
            }} />}
          <Button size="small" variant="secondary" disabled={!settings.running || !testingToken || busy}
            onClick={() => void run("test", async () => {
              await ipc.localTasksHttpTest(testingToken);
              setTestToken("");
              return "httpTestPassed";
            })}>{t("localMcp.testConnection")}</Button>
        </div>
        {renderFeedback("test")}
      </div>
    </SettingsCard>
    {confirm && <ConfirmDialog danger label={t(confirm.action === "rotate" ? "localMcp.rotateClient" : "localMcp.revokeClient")}
      message={t("localMcp.confirmClientChange", { label: confirm.client.label })} onCancel={() => setConfirm(null)}
      onConfirm={() => {
        const { action, client } = confirm;
        setConfirm(null);
        void run("credentials", async () => {
          if (action === "rotate") return issue(client.label, client);
          await ipc.localTasksHttpRevoke(client.id);
          setSettings((current) => current && { ...current, clients: current.clients.filter(({ id }) => id !== client.id) });
          if (issued?.client.id === client.id) selectCredential(null);
          onCredentialChange(client.id, null);
          return "clientRevoked";
        });
      }} />}
  </>;
}

export function LocalTaskSkillSection() {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  const [destination, setDestination] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState("");

  async function exportSkill() {
    setBusy(true);
    setError("");
    try {
      const path = await ipc.localTasksExportSkill(t("localMcp.skillFolder"));
      if (path) setDestination(path);
    } catch (reason) { setError(errorKey(reason)); }
    finally { setBusy(false); }
  }

  return <>
    <SettingsSectionLabel>{t("localMcp.skillTab")}</SettingsSectionLabel>
    <SettingsCard>
      <p className="pt-3 pr-3 text-body-2-regular text-text-primary">{t("localMcp.skillHelp")}</p>
      <div className={buttonRow}>
        <Button size="small" disabled={busy} onClick={() => void exportSkill()}>{t("localMcp.exportSkill")}</Button>
        <Button size="small" variant="secondary" onClick={() => void copyText(skill).then((ok) => {
          setCopied(ok);
          setError(ok ? "" : "copyError");
        })}>{t("localMcp.copySkill")}</Button>
      </div>
      {destination && <p className="break-all pb-3 pr-3 text-caption-1 text-text-secondary" role="status">{destination}</p>}
      {copied && <p className="pb-3 pr-3 text-caption-1 text-text-secondary" role="status">{t("localMcp.skillCopied")}</p>}
      {error && <p className="pb-3 pr-3 text-body-2-regular text-text-error-primary" role="alert">
        {t(`localMcp.${error}`, { defaultValue: t("localMcp.saveError") })}
      </p>}
    </SettingsCard>
  </>;
}

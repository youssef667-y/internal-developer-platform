# Generates the platform dashboard and the per-service template, so panels stay consistent.
# Usage, from the repository root: python monitoring/grafana/generate_dashboards.py .
import json, sys

DS = {"type": "prometheus", "uid": "prometheus"}

def target(expr, legend="", ref="A", instant=False):
    t = {"datasource": DS, "expr": expr, "legendFormat": legend or "__auto", "refId": ref, "range": not instant, "instant": instant}
    return t

class Layout:
    def __init__(self):
        self.y = 0; self.x = 0; self.row_h = 0; self.panels = []; self.next_id = 1
    def row(self, title):
        if self.x: self.y += self.row_h; self.x = 0; self.row_h = 0
        self.panels.append({"type": "row", "title": title, "id": self.next_id, "collapsed": False,
                            "gridPos": {"h": 1, "w": 24, "x": 0, "y": self.y}, "panels": []})
        self.next_id += 1; self.y += 1
    def add(self, panel, w, h):
        if self.x + w > 24: self.y += self.row_h; self.x = 0; self.row_h = 0
        panel["id"] = self.next_id; self.next_id += 1
        panel["gridPos"] = {"h": h, "w": w, "x": self.x, "y": self.y}
        panel["datasource"] = DS
        self.panels.append(panel); self.x += w; self.row_h = max(self.row_h, h)

def stat(title, expr, unit="short", desc="", thresholds=None, decimals=None):
    steps = thresholds or [{"color": "green", "value": None}]
    p = {"type": "stat", "title": title, "description": desc, "targets": [target(expr, instant=True)],
         "fieldConfig": {"defaults": {"unit": unit, "thresholds": {"mode": "absolute", "steps": steps}}, "overrides": []},
         "options": {"reduceOptions": {"calcs": ["lastNotNull"], "fields": "", "values": False}, "colorMode": "background", "graphMode": "none", "textMode": "value"}}
    if decimals is not None: p["fieldConfig"]["defaults"]["decimals"] = decimals
    return p

def ts(title, targets, unit="short", desc="", bars=False, stack=False, minv=None, novalue=None):
    custom = {"drawStyle": "bars" if bars else "line", "lineWidth": 1, "fillOpacity": 60 if bars else 10, "showPoints": "never",
              "stacking": {"mode": "normal" if stack else "none", "group": "A"}}
    d = {"unit": unit, "custom": custom}
    if minv is not None: d["min"] = minv
    if novalue is not None: d["noValue"] = novalue
    return {"type": "timeseries", "title": title, "description": desc, "targets": targets,
            "fieldConfig": {"defaults": d, "overrides": []},
            "options": {"legend": {"displayMode": "list", "placement": "bottom", "showLegend": True}, "tooltip": {"mode": "multi", "sort": "desc"}}}

def refs(*pairs):
    return [target(e, l, chr(65 + i)) for i, (e, l) in enumerate(pairs)]

RED = [{"color": "green", "value": None}, {"color": "red", "value": 1}]
AMBER = [{"color": "green", "value": None}, {"color": "orange", "value": 1}]

def platform():
    L = Layout()
    L.row("Reconciler")
    L.add(stat("Queue depth", "max(reconciler_queue_depth)", desc="Services whose desired state is not reached yet.", thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 10}]), 4, 4)
    L.add(stat("Stalled deployments", "max(reconciler_deployments_stalled)", desc="Deployments under way for more than 15 minutes.", thresholds=RED), 4, 4)
    L.add(stat("Backing off", "max(reconciler_services_backing_off)", desc="Services held back after failed reconciles.", thresholds=AMBER), 4, 4)
    L.add(stat("Passes per minute", 'sum(rate(reconciler_pass_seconds_count{loop="pending"}[5m])) * 60', desc="Zero for 5 minutes fires ReconcilerStalled.", thresholds=[{"color": "red", "value": None}, {"color": "green", "value": 0.5}], decimals=1), 4, 4)
    L.add(stat("Deployment success (24h)", 'sum(increase(deployments_finished_total{result="succeeded"}[24h])) / sum(increase(deployments_finished_total[24h]))', unit="percentunit", thresholds=[{"color": "red", "value": None}, {"color": "orange", "value": 0.8}, {"color": "green", "value": 0.95}]), 4, 4)
    L.add(stat("Control plane instances up", 'sum(up{job="control-plane"})', thresholds=[{"color": "red", "value": None}, {"color": "green", "value": 1}]), 4, 4)
    L.add(ts("Pass duration", refs(
        ('sum by (loop) (rate(reconciler_pass_seconds_sum[5m])) / sum by (loop) (rate(reconciler_pass_seconds_count[5m]))', "{{loop}} average"),
        ('max by (loop) (reconciler_pass_seconds_max)', "{{loop}} max")), unit="s"), 12, 8)
    L.add(ts("Reconcile duration p95, by mode", refs(
        ('histogram_quantile(0.95, sum by (le, mode) (rate(reconciler_reconcile_seconds_bucket[5m])))', "{{mode}}")), unit="s"), 12, 8)
    L.row("Deployments")
    L.add(ts("Deployments finished", refs(
        ('sum by (result) (increase(deployments_finished_total[10m]))', "{{result}}")), bars=True, stack=True), 8, 8)
    L.add(ts("Time to converge", refs(
        ('histogram_quantile(0.5, sum by (le) (rate(deployments_duration_seconds_bucket{result="succeeded"}[30m])))', "p50"),
        ('histogram_quantile(0.95, sum by (le) (rate(deployments_duration_seconds_bucket{result="succeeded"}[30m])))', "p95")),
        unit="s", desc="From the deploy request to a successful rollout."), 8, 8)
    L.add(ts("Services by status", refs(('max by (status) (platform_services{status!="deleted"})', "{{status}}")), stack=True), 8, 8)
    L.row("AWS")
    L.add(ts("Provider failures, by operation", refs(
        ('sum by (operation) (increase(provider_failures_total[5m]))', "{{operation}}")), bars=True, stack=True, novalue="No failures"), 12, 8)
    L.add(ts("Throttling and other reconciler errors", refs(
        ('sum(increase(provider_failures_total{throttled="true"}[5m]))', "throttled"),
        ('sum by (exception) (increase(reconciler_errors_total[5m]))', "{{exception}}")), bars=True, novalue="No failures"), 12, 8)
    L.row("Control plane")
    L.add(ts("API requests, by status", refs(
        ('sum by (status) (rate(http_server_requests_seconds_count{job="control-plane", uri!~"/actuator.*"}[5m]))', "{{status}}")), unit="reqps", stack=True), 8, 8)
    L.add(ts("API latency p95, by route", refs(
        ('histogram_quantile(0.95, sum by (le, method, uri) (rate(http_server_requests_seconds_bucket{job="control-plane", uri!~"/actuator.*"}[5m])))', "{{method}} {{uri}}")), unit="s"), 8, 8)
    L.add(ts("Database connections", refs(
        ('sum by (instance) (hikaricp_connections_active{job="control-plane"})', "active {{instance}}"),
        ('sum by (instance) (hikaricp_connections_pending{job="control-plane"})', "waiting {{instance}}")), minv=0), 8, 8)
    L.add(ts("JVM heap", refs(('sum by (instance) (jvm_memory_used_bytes{job="control-plane", area="heap"})', "{{instance}}")), unit="bytes"), 12, 7)
    L.add(ts("GC pause time", refs(('sum by (instance) (rate(jvm_gc_pause_seconds_sum{job="control-plane"}[5m]))', "{{instance}}")), unit="s"), 12, 7)
    return {
        "uid": "mini-paas-control-plane", "title": "Mini-PaaS control plane", "tags": ["mini-paas", "platform"],
        "timezone": "browser", "schemaVersion": 39, "version": 1, "editable": False, "refresh": "30s",
        "time": {"from": "now-3h", "to": "now"}, "panels": L.panels,
        "annotations": {"list": [{"builtIn": 1, "datasource": {"type": "grafana", "uid": "-- Grafana --"}, "enable": True, "hide": True, "iconColor": "rgba(0, 211, 255, 1)", "name": "Annotations & Alerts", "type": "dashboard"}]},
        "templating": {"list": []},
        "description": "Is the platform healthy? Reconciler, deployments, AWS errors and the control plane process. Alert rules: monitoring/prometheus/rules.",
    }

def service():
    S = '__SERVICE_ID__'
    tg = f'tag_service="{S}"'
    sid = f'service_id="{S}"'
    L = Layout()
    L.row("Traffic")
    L.add(stat("Running tasks", f'max(platform_service_replicas_running{{{sid}}})', thresholds=[{"color": "red", "value": None}, {"color": "green", "value": 1}]), 4, 4)
    L.add(stat("Desired tasks", f'max(platform_service_replicas_desired{{{sid}}})'), 4, 4)
    L.add(stat("Live revision", f'max(platform_service_revision_live{{{sid}}})', desc="The revision of the newest successful deployment."), 4, 4)
    L.add(stat("Requests (1h)", f'sum(sum_over_time(aws_applicationelb_request_count_sum{{{tg}}}[1h]))'), 4, 4)
    L.add(stat("5xx (1h)", f'sum(sum_over_time(aws_applicationelb_httpcode_target_5_xx_count_sum{{{tg}}}[1h])) / sum(sum_over_time(aws_applicationelb_request_count_sum{{{tg}}}[1h]))', unit="percentunit", thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 0.01}, {"color": "red", "value": 0.05}]), 4, 4)
    L.add(stat("Unhealthy targets", f'max(aws_applicationelb_un_healthy_host_count_average{{{tg}}})', thresholds=RED), 4, 4)
    L.add(ts("Requests per second", refs(
        (f'sum(aws_applicationelb_request_count_sum{{{tg}}}) / 60', "requests"),
        (f'sum(aws_applicationelb_httpcode_target_5_xx_count_sum{{{tg}}}) / 60', "5xx"),
        (f'sum(aws_applicationelb_httpcode_target_4_xx_count_sum{{{tg}}}) / 60', "4xx")), unit="reqps",
        desc="From the load balancer, per minute (CloudWatch via YACE)."), 12, 8)
    L.add(ts("Response time", refs(
        (f'max(aws_applicationelb_target_response_time_average{{{tg}}})', "average"),
        (f'max(aws_applicationelb_target_response_time_p95{{{tg}}})', "p95")), unit="s"), 12, 8)
    L.row("Tasks")
    L.add(ts("Running against desired tasks", refs(
        (f'max(platform_service_replicas_running{{{sid}}})', "running"),
        (f'max(platform_service_replicas_desired{{{sid}}})', "desired"),
        (f'max(aws_applicationelb_healthy_host_count_average{{{tg}}})', "healthy targets")), minv=0), 8, 8)
    L.add(ts("CPU", refs(
        (f'max(aws_ecs_cpuutilization_average{{{tg}}})', "average"),
        (f'max(aws_ecs_cpuutilization_maximum{{{tg}}})', "maximum")), unit="percent", minv=0), 8, 8)
    L.add(ts("Memory", refs(
        (f'max(aws_ecs_memory_utilization_average{{{tg}}})', "average"),
        (f'max(aws_ecs_memory_utilization_maximum{{{tg}}})', "maximum")), unit="percent", minv=0), 8, 8)
    return {
        "uid": "__DASHBOARD_UID__", "title": "__SERVICE_NAME__", "tags": ["mini-paas", "service"],
        "timezone": "browser", "schemaVersion": 39, "version": 1, "editable": False, "refresh": "1m",
        "time": {"from": "now-6h", "to": "now"}, "panels": L.panels,
        "annotations": {"list": [
            {"builtIn": 1, "datasource": {"type": "grafana", "uid": "-- Grafana --"}, "enable": True, "hide": True, "iconColor": "rgba(0, 211, 255, 1)", "name": "Annotations & Alerts", "type": "dashboard"},
            {"datasource": DS, "enable": True, "iconColor": "purple", "name": "Deployments",
             "expr": f'changes(max(platform_service_revision_live{{{sid}}})[2m:30s]) > 0',
             "step": "30s", "titleFormat": "Deployment", "textFormat": "A new revision went live", "useValueForTime": False}]},
        "templating": {"list": []},
        "description": "Created by the Mini-PaaS control plane for service __SERVICE_ID__. Edits are overwritten on the next deploy.",
    }

out = sys.argv[1]
json.dump(platform(), open(f"{out}/monitoring/grafana/dashboards/platform/control-plane.json", "w"), indent=2)
json.dump(service(), open(f"{out}/warmup/api/src/main/resources/grafana/service-dashboard.json", "w"), indent=2)
print("ok")

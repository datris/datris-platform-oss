import { NgModule, provideZoneChangeDetection } from '@angular/core';
import { BrowserModule } from '@angular/platform-browser';
import { FormsModule } from '@angular/forms';
import { AppComponent } from './app.component';
import { ResizableColumnsDirective } from './shared/resizable-columns.directive';
import { RecoveryModeRowComponent } from './shared/recovery-mode-row/recovery-mode-row.component';
import { PipelinesComponent } from './pipelines/pipelines.component';
import { PipelineCreateComponent } from './pipeline-create/pipeline-create.component';
import { PipelineEditComponent } from './pipeline-edit/pipeline-edit.component';
import { PipelineConfigFormComponent } from './pipeline-config-form/pipeline-config-form.component';
import { PipelineDqTxEditorComponent } from './pipeline-dq-tx-editor/pipeline-dq-tx-editor.component';
import { PipelineViewComponent } from './pipeline-view/pipeline-view.component';
import { DestTypesDialogComponent } from './dest-types-dialog/dest-types-dialog.component';
import { PipelineStatusComponent } from './pipeline-status/pipeline-status.component';
import { PipelineDetailComponent } from './pipeline-detail/pipeline-detail.component';
import { SearchComponent } from './search/search.component';
import { SearchChatPanelComponent } from './search/search-chat/search-chat-panel.component';
import { McpComponent } from './mcp/mcp.component';
import { SecretsComponent } from './secrets/secrets.component';
import { ApiKeyPromptComponent } from './api-key-prompt/api-key-prompt.component';
import { ConfigurationComponent } from './configuration/configuration.component';
import { DataSourcesComponent } from './configuration/data-sources/data-sources.component';
import { CodeRepoComponent } from './configuration/code-repo/code-repo.component';
import { TapsComponent } from './taps/taps.component';
import { TapOwnerDialogComponent } from './taps/tap-owner-dialog/tap-owner-dialog.component';
import { TapCreateComponent } from './tap-create/tap-create.component';
import { TapRunComponent } from './tap-run/tap-run.component';
import { DataCatalogComponent } from './data-catalog/data-catalog.component';
import { LineageGraphComponent } from './lineage-graph/lineage-graph.component';
import { AgentMonitorComponent } from './agent-monitor/agent-monitor.component';
import { AssistantComponent } from './assistant/assistant.component';
import { McpShellComponent } from './mcp-shell/mcp-shell.component';
import { OpsShellComponent } from './ops-shell/ops-shell.component';
import { ActivityComponent } from './activity/activity.component';
import { OpsChatPanelComponent } from './ops-chat/ops-chat-panel.component';
import { CatalogChatPanelComponent } from './catalog-chat/catalog-chat-panel.component';
import { ConfigChatPanelComponent } from './config-chat/config-chat-panel.component';
import { LoginComponent } from './login/login.component';
import { ChangePasswordModalComponent } from './change-password-modal/change-password-modal.component';
import { UsersComponent } from './configuration/users/users.component';
import { KeysComponent } from './configuration/keys/keys.component';
import { AuditLogComponent } from './configuration/audit-log/audit-log.component';
import { DataAccessComponent } from './configuration/data-access/data-access.component';
import { AgentPolicyComponent } from './configuration/agent-policy/agent-policy.component';
import { DoctorComponent } from './configuration/doctor/doctor.component';
import { IncidentEvidenceComponent } from './activity/incident-evidence/incident-evidence.component';
import { VersionHistoryComponent } from './version-history/version-history.component';
import { AppRoutingModule } from './app-routing.module';
import { provideHttpClient, withInterceptors } from '@angular/common/http';
import { apiKeyInterceptor } from './api-key.interceptor';
import { authErrorInterceptor } from './auth-error.interceptor';
import { MaterialModule } from './material.module';
import { NgxEchartsModule } from 'ngx-echarts';

@NgModule({
  declarations: [
    AppComponent,
    ResizableColumnsDirective,
    PipelinesComponent,
    PipelineCreateComponent,
    PipelineEditComponent,
    PipelineConfigFormComponent,
    PipelineDqTxEditorComponent,
    PipelineViewComponent,
    DestTypesDialogComponent,
    PipelineStatusComponent,
    PipelineDetailComponent,
    SearchComponent,
    SearchChatPanelComponent,
    McpComponent,
    SecretsComponent,
    ApiKeyPromptComponent,
    ConfigurationComponent,
    DataSourcesComponent,
    CodeRepoComponent,
    TapsComponent,
    TapOwnerDialogComponent,
    TapCreateComponent,
    TapRunComponent,
    RecoveryModeRowComponent,
    DataCatalogComponent,
    LineageGraphComponent,
    AgentMonitorComponent,
    AssistantComponent,
    McpShellComponent,
    OpsShellComponent,
    ActivityComponent,
    OpsChatPanelComponent,
    CatalogChatPanelComponent,
    ConfigChatPanelComponent,
    LoginComponent,
    ChangePasswordModalComponent,
    UsersComponent,
    KeysComponent,
    AuditLogComponent,
    DataAccessComponent,
    AgentPolicyComponent,
    DoctorComponent,
    VersionHistoryComponent,
    IncidentEvidenceComponent
  ],
  imports: [
    BrowserModule,
    FormsModule,
    AppRoutingModule,
    MaterialModule,
    NgxEchartsModule.forRoot({ echarts: () => import('echarts') })
  ],
  providers: [
    provideZoneChangeDetection({ eventCoalescing: true }),
    provideHttpClient(withInterceptors([apiKeyInterceptor, authErrorInterceptor]))
  ],
  bootstrap: [AppComponent]
})
export class AppModule { }

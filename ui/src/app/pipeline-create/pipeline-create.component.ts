import { Component, OnInit, HostListener } from '@angular/core';
import { ActivatedRoute, Router } from '@angular/router';
import { HttpClient } from '@angular/common/http';
import { PipelineService } from '../pipeline.service';
import { SearchService } from '../search.service';
import { HealthService } from '../health.service';
import { TapService } from '../tap.service';
import { AuthService } from '../auth.service';
import { editableCatalogsOf, isCatalogRefusal, isRestrictedUser } from '../shared/catalog-access';
import { caseTwinMessage, findCaseTwin, reservedCatalogName, sanitizeCatalogName, tapCatalogName, sanitizeIdentifier } from '../shared/sanitize';
import { httpErrorExplanation, httpErrorText } from '../shared/http-error';
import { deleteWarnings } from '../delete-warnings';

interface FieldProtect {
  method: string;
  preserve?: string | null;
}

interface SchemaField {
  name: string;
  type: string;
  // Wizard-only state: protect is always an object here (method '' = None) so the
  // select can bind to it; buildConfig() emits it only when a method is set.
  protect?: FieldProtect;
  // Classifier suggestion shown until the user keeps or clears it. `applied` is
  // true when the suggestion filled an empty protect (Clear then wipes it).
  // `refused` is set when the guard would refuse the suggested method for this
  // field (method is then '' and there is nothing to Keep).
  // `preset` marks a proposal from a preset (rendered "preset proposes …").
  suggested?: {
    method: string; preserve?: string | null; reason: string; applied?: boolean;
    refused?: { method: string; problem: string };
    preset?: boolean;
  } | null;
  protectError?: string;
  // Wizard-only: identifier class the preset gave this field (shown as a chip).
  presetClass?: string | null;
  // Wizard-only: exempted from the enforced preset. Tracked on the field
  // object so a rename carries it; names are emitted at buildConfig.
  presetExempt?: boolean;
}

/** Normalise a source field for the wizard: name, type and a protect object. */
function wizardField(f: any): SchemaField {
  const p = f?.protect;
  return {
    name: f?.name ?? '',
    type: f?.type ?? 'string',
    protect: { method: (p && p.method) || '', preserve: (p && p.preserve) || null }
  };
}

/** Protect methods that only apply to string fields (drop works on any type). */
const STRING_ONLY_METHODS = ['hmac', 'mask', 'redact', 'encrypt'];

@Component({
    selector: 'app-pipeline-create',
    templateUrl: './pipeline-create.component.html',
    styleUrls: ['./pipeline-create.component.css'],
    standalone: false
})
export class PipelineCreateComponent implements OnInit {
  isEditMode = false;
  /** Route name of the pipeline being edited; '' on create. */
  editName = '';
  step = 1;
  error = '';
  /** The message of the last refused validation-schema upload, so a later
   *  successful upload clears it (and only it). */
  private schemaUploadError = '';
  /** A validation-schema upload is in flight (the Uploaded hint is hidden). */
  schemaUploading = false;
  /** The schema file name the server stored in this session; the
   *  "Uploaded:" hint shows only while it is the pipeline's schema. */
  schemaUploadedName = '';
  /** Counts upload requests; only the latest one's answer is applied. */
  private schemaUploadSeq = 0;
  creating = false;
  generatingSchema = false;
  /** True when the last Generate Schema / sample analysis result says the
   * server withheld row values from the model (DATRIS_AI_SAMPLE_VALUES=false). */
  valuesWithheld = false;
  /** True when the last Generate Schema / sample analysis result says the
   * model declined the request, so fields are all-string from the header. */
  aiDeclined = false;
  /** Step 5's own decline flag: set only by the step-5 sample summary
   * (autoProfileSampleFile), an independent model call, so it never changes
   * what steps 1 and 3 say about the schema fields. */
  profileAiDeclined = false;
  /** True when a generate-schema result turned Header off because the
   * server found that line 1 is data (columns numbered). */
  headerAdjusted = false;
  sampleFileDetected = false;

  // Step 1 — Basics + Source
  pipelineName = '';
  catalog = '';
  tagsInput = '';
  provenanceStamp = false;
  derivedCopy = false;
  availableCatalogs: string[] = [];
  showNewCatalog = false;
  newCatalogName = '';
  newCatalogError = '';
  /** Catalog-scoped access: true for a restricted user (from /me). The
   *  catalog field then offers only the user's edit/own catalogs. */
  restricted = false;
  /** A server refusal about the catalog (e.g. "Choose a catalog: ..."), shown under the field. */
  catalogError = '';
  pipelineSource = 'file';  // 'file' | 'tap' | 'manual'
  sampleFile: File | null = null;
  sourceType = 'csv';
  taps: any[] = [];
  selectedTapName = '';

  // Step 2 — Source config
  csvDelimiter = ',';
  csvEncoding = 'UTF-8';
  csvHeader = true;
  jsonEveryRow = false;
  showJsonInfo = false;
  showXmlInfo = false;
  xmlEveryRow = false;
  unstructuredExtension = 'pdf';

  // Preprocessor (optional, shown in Step 2)
  showPreprocessorInfo = false;
  usePreprocessor = false;
  ppEndpoint = '';
  ppAsync = false;
  ppBearerToken = '';
  ppApiKey = '';
  ppTimeout = 300000;

  // Step 3 — Schema
  schemaDbName = 'datris';
  schemaFields: SchemaField[] = [wizardField({})];
  schemaFile: File | null = null;

  // Field protection (Source Schema step)
  protectMethods = ['hmac', 'mask', 'redact', 'drop', 'encrypt'];
  /** One line per Protect option, shown from the info button on the column header. */
  protectHelp: { method: string; text: string }[] = [
    { method: 'None', text: 'The value is written unchanged.' },
    { method: 'hmac', text: 'Replaced by a keyed one-way hash (64 hex chars). The same input always gives the same token, so joins, grouping and upserts still work. The original cannot be recovered. Use for identifiers; the only option for a key field.' },
    { method: 'mask', text: 'Mostly replaced by asterisks; Keep picks what stays readable: nothing, the last 4 characters, an email domain, or a leading year. One-way, not stable for joins.' },
    { method: 'redact', text: 'Replaced by the fixed text [REDACTED]. Nothing of the value survives.' },
    { method: 'drop', text: 'The column is removed from the data and from the destination table.' },
    { method: 'encrypt', text: 'Stored as AES-256-GCM ciphertext (enc:v1:…), longer than the input. The only reversible option: an operator with the protect:reveal capability can decrypt it through an audited endpoint. Never suggested automatically.' }
  ];
  protectHelpOpen = false;

  toggleProtectHelp(event: MouseEvent): void {
    event.stopPropagation();
    this.protectHelpOpen = !this.protectHelpOpen;
  }

  @HostListener('document:click')
  closeProtectHelp(): void {
    this.protectHelpOpen = false;
  }
  preserveOptions: Array<{ value: string | null; label: string }> = [
    { value: null, label: 'Mask all' },
    { value: 'last4', label: 'Keep last 4' },
    { value: 'domain', label: 'Keep email domain' },
    { value: 'year', label: 'Keep year' },
    { value: 'first3', label: 'Keep first 3' }
  ];
  suggestingProtection = false;

  // Field protection preset (delimited sources only; the server refuses it on
  // JSON, XML and unstructured). Enforced presets are saved as
  // protection.preset / protection.presetExempt.
  presets: Array<{ value: string; label: string }> = [
    { value: 'hipaa-safe-harbor', label: 'HIPAA Safe Harbor' }
  ];
  selectedPreset: string | null = null;
  enforcePreset = true;
  /** Last preset response: {fields, unclassified, review}; null before Apply. */
  presetResult: { fields: any[]; unclassified: string[]; review: string[] } | null = null;
  /** Exemptions loaded from the saved pipeline that match no field; shown as
   *  dropped on save. */
  staleExemptNames: string[] = [];
  /** Exemption names as saved (order and spelling kept on an untouched save). */
  private loadedExemptNames: string[] = [];
  applyingPreset = false;
  /** True once Apply succeeded for the selected preset in this session. */
  private presetApplied = false;
  /** Set when the latest read-only preset call failed: the summary keeps the
   *  last result and adds "classes unavailable" with a Retry link. */
  presetUnavailable: string | null = null;
  /** Sequence of preset requests; a response whose number is not current
   *  (a newer request, or the schema was replaced) is dropped. */
  private presetSeq = 0;
  /** Signature (preset + names/types) of the last request; an unchanged
   *  refresh is skipped. */
  private lastPresetSignature: string | null = null;
  /** Preset id as loaded and recognised by this build (normalised); a saved
   *  preset stays enforced on save without Apply. */
  loadedPresetId: string | null = null;
  /** True when the loaded protection.preset is not one this build lists: it
   *  and presetExempt are re-emitted unchanged. */
  private foreignPreset = false;
  /** The protection block as loaded, re-emitted unchanged when untouched
   *  (keeps purgeSource and any key this wizard does not edit). */
  private loadedProtection: any = null;

  // Step 7 — Destination Schema (CSV only)
  destSchemaFields: SchemaField[] = [];

  // Step 5 — Data Quality
  dqValidateHeader = false;
  dqValidationSchema = '';
  dqSchemaMode = 'upload';
  dqSchemaName = '';
  dqSampleData = '';
  dqGenerating = false;
  dqGenerateError = '';
  dqUseAiRule = false;
  dqAiInstruction = '';
  dqAiOnFailureIsError = false;
  dqProfileSummary = '';

  // Step 6 — Transformation
  txTrimWhitespace = false;
  txDeduplicate = false;
  txAiInstruction = '';

  // Step 7 — Destination
  destType = 'postgres';
  // Structured destinations installed on this instance, from
  // /api/v1/destinations/available. null = unknown (not loaded yet, or the
  // call failed). FAIL-OPEN: when null, every destination renders enabled —
  // a transient availability blip must never hide options from the user.
  availableDestinations: string[] | null = null;
  pgDbName = 'datris';
  dbTruncateBeforeWrite = false;
  pgSchema = 'public';
  pgTable = '';
  mongoDbName = 'datris';
  mongoTable = '';
  osPrefix = '';
  osFormat = 'parquet';
  osWriteMode = 'append';
  osKeyFields: string[] = [];
  osBucket = '';
  osDeleteBeforeWrite = false;
  osPartitionBy: string[] = [];
  osProvider: 'minio' | 's3' = 'minio';
  osEndpoint = '';
  osCredentialsSecret = '';
  pgKeyFields: string[] = [];
  sfCredentialsSecret = '';
  sfWarehouse = '';
  sfRole = '';
  sfDbName = '';
  sfSchema = 'PUBLIC';
  sfTable = '';
  sfKeyFields: string[] = [];
  dbxCredentialsSecret = '';
  dbxWarehouse = '';
  /** True when the selected Databricks secret has a warehouse-like field
   *  (names only); the destination's warehouse may then be left blank. */
  dbxSecretHasWarehouse = false;
  dbxCatalog = '';
  dbxSchema = 'default';
  dbxTable = '';
  dbxKeyFields: string[] = [];
  mssqlCredentialsSecret = '';
  mssqlDbName = '';
  mssqlSchema = 'dbo';
  mssqlTable = '';
  mssqlKeyFields: string[] = [];
  mongoKeyFields: string[] = [];
  kafkaTopic = '';
  amqQueue = '';
  restEndpointUrl = '';
  restEndpointBearerToken = '';
  restEndpointTimeout = 300000;
  restEndpointApiKey = '';
  restEndpointAsync = false;
  vectorCollection = '';
  vectorTable = '';
  vectorSchema = 'public';
  vectorClassName = '';
  chunkStrategy = 'recursive';
  chunkSize = 500;
  chunkOverlap = 50;
  embeddingSecret = 'oss/embedding';
  vectorSecret = '';

  // Step 5 — Review
  configJson = '';

  // Metadata for dropdowns
  pgSchemas: string[] = [];
  pgTables: string[] = [];
  mongoCollections: string[] = [];

  fieldTypes = ['string', 'int', 'bigint', 'float', 'double', 'boolean', 'date', 'timestamp'];

  /** Look up the Databricks secret's field NAMES (values are discarded) to
   *  show whether its warehouse will be used when the field is left blank. */
  checkDbxSecretWarehouse(): void {
    const name = this.dbxCredentialsSecret.trim();
    this.dbxSecretHasWarehouse = false;
    if (!name) return;
    this.http.get<any>('/api/v1/secrets/' + encodeURIComponent(name)).subscribe({
      next: (data) => {
        if (name !== this.dbxCredentialsSecret.trim()) return;
        const wanted = ['warehouse', 'httppath', 'http_path', 'databricks_warehouse'];
        const fields = (data && typeof data.fields === 'object' && data.fields) || {};
        this.dbxSecretHasWarehouse = Object.keys(fields).some(k => wanted.includes(k.toLowerCase()) && String(fields[k] ?? '').trim() !== '');
      },
      error: () => { this.dbxSecretHasWarehouse = false; }
    });
  }

  constructor(private pipelineService: PipelineService, private searchService: SearchService, public healthService: HealthService, private tapService: TapService, private route: ActivatedRoute, private router: Router, private http: HttpClient, public auth: AuthService) { }

  ngOnInit(): void {
    // Catalog-scoped access: a restricted user files work only in an
    // edit/own catalog. Read from /me via AuthService, never from lists.
    this.restricted = isRestrictedUser(this.auth);
    if (this.restricted) {
      this.availableCatalogs = editableCatalogsOf(this.auth);
      if (this.availableCatalogs.length === 1) this.catalog = this.availableCatalogs[0];
    }
    this.http.get<any>('/api/v1/version').subscribe({
      next: (data) => {
        // Canonical db names are server-chosen; UI displays, never edits.
        this.pgDbName = data.postgresDatabase || 'datris';
        this.mongoDbName = data.mongodbDatabase || 'datris';
      }
    });

    // Which structured destinations are installed (mirrors the document-tap
    // wizard's vector-store availability check on modal open).
    this.pipelineService.getAvailableDestinations().subscribe({
      next: (dests) => this.availableDestinations = dests || null,
      // Fail-open: on error/timeout keep null so all destinations stay
      // enabled — an availability blip must never hide options.
      error: () => this.availableDestinations = null
    });

    // Load taps for "Create from Tap" option + extract catalogs. Catalogs
    // are collected from BOTH taps and pipelines (and from __catalog__
    // placeholder taps, which represent empty catalogs created via the
    // Catalog page). Pulling from taps alone misses catalogs that contain
    // only pipelines — when the wizard opens for such a pipeline, the
    // dropdown lacks a matching option, the displayed value diverges from
    // this.catalog, and a subsequent save can write null to the server.
    const collectedCatalogs = new Set<string>();
    const finalizeCatalogs = () => {
      if (this.restricted) return; // the editable list from /me stands
      this.availableCatalogs = Array.from(collectedCatalogs).sort();
    };
    this.tapService.getTaps().subscribe({
      next: (data) => {
        const allTaps = data || [];
        this.taps = allTaps.filter((t: any) => t.lastTestRunDataType || t.lastRunDataType)
                        .sort((a: any, b: any) => (a.name || '').localeCompare(b.name || ''));
        allTaps.forEach((t: any) => {
          // Real tap with a catalog assignment, OR a placeholder for an empty
          // catalog (legacy placeholders may have an empty catalog field).
          const c = tapCatalogName(t);
          if (c) collectedCatalogs.add(c);
        });
        finalizeCatalogs();
      },
      error: () => {}
    });
    this.pipelineService.getPipelines().subscribe({
      next: (pipelines: any[]) => {
        (pipelines || []).forEach((p: any) => { if (p.catalog) collectedCatalogs.add(p.catalog); });
        finalizeCatalogs();
      },
      error: () => {}
    });

    // Pre-fill the catalog field when the user entered Create from a specific
    // catalog (e.g. clicked Create Pipeline inside a catalog card). Uncataloged
    // means "no catalog assignment" — leave the field empty.
    const catalogParam = this.route.snapshot.queryParamMap.get('catalog');
    if (catalogParam && catalogParam !== 'Uncataloged' && (!this.restricted || this.availableCatalogs.includes(catalogParam))) {
      this.catalog = catalogParam;
    }

    const editName = this.route.snapshot.paramMap.get('name');
    if (editName) {
      this.isEditMode = true;
      this.editName = editName;
      this.pipelineService.getPipeline(editName).subscribe({
        next: (config) => this.loadFromConfig(config),
        error: (err) => this.error = 'Failed to load dataset: ' + httpErrorText(err)
      });
    }
  }

  /** Key Fields multi-select is bound by hand (see template comment). */
  onOsKeyFieldsChange(target: EventTarget | null): void {
    const select = target as HTMLSelectElement | null;
    if (!select) return;
    this.osKeyFields = Array.from(select.selectedOptions).map(o => o.value).filter(v => !!v);
  }

  loadFromConfig(config: any): void {
    this.pipelineName = config.name || '';
    this.catalog = config.catalog || '';
    // Keep the select and the model in step when a restricted user opens an
    // item whose catalog is not one of their filing targets.
    if (this.restricted && this.catalog && !this.availableCatalogs.includes(this.catalog)) {
      this.availableCatalogs = [...this.availableCatalogs, this.catalog].sort();
    }
    this.tagsInput = (config.tags || []).join(', ');
    this.provenanceStamp = !!config.provenance?.stamp;
    this.derivedCopy = config.authoritative === false;
    this.sampleFileDetected = true; // skip sample file prompt

    // Detect source type
    const fa = config.source?.fileAttributes;
    if (fa?.csvAttributes) {
      this.sourceType = 'csv';
      this.csvDelimiter = fa.csvAttributes.delimiter || ',';
      this.csvEncoding = fa.csvAttributes.encoding || 'UTF-8';
      this.csvHeader = fa.csvAttributes.header !== false;
    } else if (fa?.jsonAttributes) {
      this.sourceType = 'json';
      this.jsonEveryRow = fa.jsonAttributes.everyRowContainsObject || false;
    } else if (fa?.xmlAttributes) {
      this.sourceType = 'xml';
      this.xmlEveryRow = fa.xmlAttributes.everyRowContainsObject || false;
    } else if (fa?.unstructuredAttributes) {
      this.sourceType = 'unstructured';
      this.unstructuredExtension = fa.unstructuredAttributes.fileExtension || 'pdf';
    }

    // Schema
    if (config.source?.schemaProperties) {
      this.schemaDbName = config.source.schemaProperties.dbName || 'datris';
      if (config.source.schemaProperties.fields) {
        this.schemaFields = config.source.schemaProperties.fields.map((f: any) => wizardField(f));
      }
    }

    // Field protection block (purgeSource, preset, presetExempt): kept as loaded
    // so an untouched save re-emits it unchanged.
    this.loadedProtection = config.protection && typeof config.protection === 'object'
      ? JSON.parse(JSON.stringify(config.protection)) : null;
    this.presetResult = null;
    this.presetUnavailable = null;
    this.presetApplied = false;
    this.presetSeq++;
    this.applyingPreset = false;
    this.lastPresetSignature = null;
    const savedPreset = this.loadedProtection?.preset;
    const savedId = savedPreset ? String(savedPreset).trim().toLowerCase() : '';
    const known = this.presets.find(p => p.value === savedId);
    this.selectedPreset = known ? known.value : null;
    this.loadedPresetId = this.selectedPreset;
    this.foreignPreset = !!savedPreset && !known;
    this.enforcePreset = true;
    this.loadedExemptNames = Array.isArray(this.loadedProtection?.presetExempt)
      ? this.loadedProtection.presetExempt.filter((x: any) => typeof x === 'string') : [];
    this.markLoadedExemptions();

    // Data Quality
    if (config.dataQuality) {
      const dq = config.dataQuality;
      this.dqValidateHeader = dq.validateFileHeader || (dq.validationSchema ? true : false);
      this.dqValidationSchema = dq.validationSchema || '';
      if (dq.aiRule) {
        this.dqUseAiRule = true;
        this.dqAiInstruction = dq.aiRule.instruction || '';
        this.dqAiOnFailureIsError = dq.aiRule.onFailureIsError || false;
      }
    }

    // Transformation
    if (config.transformation?.aiTransformation) {
      this.txAiInstruction = config.transformation.aiTransformation.instruction || '';
      // Set checkboxes based on instruction text
      this.txTrimWhitespace = this.txAiInstruction.includes('Trim leading/trailing whitespace');
      this.txDeduplicate = this.txAiInstruction.includes('Remove duplicate rows');
    }

    // Preprocessor
    if (config.preprocessor) {
      this.usePreprocessor = true;
      this.ppEndpoint = config.preprocessor.endpoint || '';
      this.ppAsync = config.preprocessor.async || false;
      this.ppBearerToken = config.preprocessor.bearerToken || '';
      this.ppApiKey = config.preprocessor.apiKey || '';
      this.ppTimeout = config.preprocessor.timeoutMs || (config.preprocessor.timeoutSeconds ? config.preprocessor.timeoutSeconds * 1000 : 300000);
    }

    // Destination schema
    if (config.destination?.schemaProperties?.fields) {
      this.destSchemaFields = config.destination.schemaProperties.fields.map((f: any) => ({
        name: f.name, type: f.type
      }));
    }

    // Destination
    const dest = config.destination;
    if (dest?.database?.usePostgres) {
      this.destType = 'postgres';
      this.pgDbName = dest.database.dbName || 'datris';
      this.pgSchema = dest.database.schema || 'public';
      this.pgTable = dest.database.table || '';
      this.dbTruncateBeforeWrite = !!dest.database.truncateBeforeWrite;
      this.pgKeyFields = Array.isArray(dest.database.keyFields) ? [...dest.database.keyFields] : [];
    } else if (dest?.database?.useMongoDB) {
      this.destType = 'mongodb';
      this.mongoDbName = dest.database.dbName || 'datris';
      this.mongoTable = dest.database.table || '';
      this.dbTruncateBeforeWrite = !!dest.database.truncateBeforeWrite;
      this.mongoKeyFields = Array.isArray(dest.database.keyFields) ? [...dest.database.keyFields] : [];
    } else if (dest?.database?.useSnowflake) {
      this.destType = 'snowflake';
      this.sfDbName = dest.database.dbName || '';
      this.sfSchema = dest.database.schema || 'PUBLIC';
      this.sfTable = dest.database.table || '';
      this.sfWarehouse = dest.database.warehouse || '';
      this.sfRole = dest.database.role || '';
      this.sfCredentialsSecret = dest.database.credentialsSecret || '';
      this.dbTruncateBeforeWrite = !!dest.database.truncateBeforeWrite;
      this.sfKeyFields = Array.isArray(dest.database.keyFields) ? [...dest.database.keyFields] : [];
    } else if (dest?.scratch) {
      // Nothing to reopen beyond the selection — scratch has no fields.
      this.destType = 'scratch';
    } else if (dest?.database?.useDatabricks) {
      this.destType = 'databricks';
      this.dbxCatalog = dest.database.dbName || '';
      this.dbxSchema = dest.database.schema || 'default';
      this.dbxTable = dest.database.table || '';
      this.dbxWarehouse = dest.database.warehouse || '';
      this.dbxCredentialsSecret = dest.database.credentialsSecret || '';
      this.checkDbxSecretWarehouse();
      this.dbTruncateBeforeWrite = !!dest.database.truncateBeforeWrite;
      this.dbxKeyFields = Array.isArray(dest.database.keyFields) ? [...dest.database.keyFields] : [];
    } else if (dest?.database?.useSqlServer) {
      this.destType = 'sqlserver';
      this.mssqlDbName = dest.database.dbName || '';
      this.mssqlSchema = dest.database.schema || 'dbo';
      this.mssqlTable = dest.database.table || '';
      this.mssqlCredentialsSecret = dest.database.credentialsSecret || '';
      this.dbTruncateBeforeWrite = !!dest.database.truncateBeforeWrite;
      this.mssqlKeyFields = Array.isArray(dest.database.keyFields) ? [...dest.database.keyFields] : [];
    } else if (dest?.objectStore) {
      this.destType = 'objectstore';
      this.osPrefix = dest.objectStore.prefixKey || '';
      this.osFormat = dest.objectStore.fileFormat || 'parquet';
      this.osWriteMode = dest.objectStore.writeMode || 'append';
      this.osKeyFields = Array.isArray(dest.objectStore.keyFields) ? [...dest.objectStore.keyFields] : [];
      this.osBucket = dest.objectStore.destinationBucketOverride || '';
      this.osDeleteBeforeWrite = !!dest.objectStore.deleteBeforeWrite;
      this.osPartitionBy = Array.isArray(dest.objectStore.partitionBy) ? [...dest.objectStore.partitionBy] : [];
      this.osProvider = (dest.objectStore.provider === 's3') ? 's3' : 'minio';
      this.osEndpoint = dest.objectStore.endpoint || '';
      this.osCredentialsSecret = dest.objectStore.credentialsSecret || '';
    } else if (dest?.kafka) {
      this.destType = 'kafka';
      this.kafkaTopic = dest.kafka.topic || '';
    } else if (dest?.activeMQ) {
      this.destType = 'activemq';
      this.amqQueue = dest.activeMQ.queueName || '';
    } else if (dest?.restEndpoint) {
      this.destType = 'restendpoint';
      this.restEndpointUrl = dest.restEndpoint.endpoint || '';
      this.restEndpointAsync = dest.restEndpoint.async || false;
      this.restEndpointBearerToken = dest.restEndpoint.bearerToken || '';
      this.restEndpointTimeout = dest.restEndpoint.timeoutMs || (dest.restEndpoint.timeoutSeconds ? dest.restEndpoint.timeoutSeconds * 1000 : 300000);
      this.restEndpointApiKey = dest.restEndpoint.apiKey || '';
    } else if (dest?.qdrant) {
      this.destType = 'qdrant';
      this.vectorCollection = dest.qdrant.collectionName || '';
      this.embeddingSecret = dest.qdrant.embeddingSecretName || 'oss/embedding';
      this.vectorSecret = dest.qdrant.qdrantSecretName || 'oss/qdrant';
      this.loadChunking(dest.qdrant.chunking);
    } else if (dest?.weaviate) {
      this.destType = 'weaviate';
      this.vectorClassName = dest.weaviate.className || '';
      this.embeddingSecret = dest.weaviate.embeddingSecretName || 'oss/embedding';
      this.vectorSecret = dest.weaviate.weaviateSecretName || 'oss/weaviate';
      this.loadChunking(dest.weaviate.chunking);
    } else if (dest?.milvus) {
      this.destType = 'milvus';
      this.vectorCollection = dest.milvus.collectionName || '';
      this.embeddingSecret = dest.milvus.embeddingSecretName || 'oss/embedding';
      this.vectorSecret = dest.milvus.milvusSecretName || 'oss/milvus';
      this.loadChunking(dest.milvus.chunking);
    } else if (dest?.chroma) {
      this.destType = 'chroma';
      this.vectorCollection = dest.chroma.collectionName || '';
      this.embeddingSecret = dest.chroma.embeddingSecretName || 'oss/embedding';
      this.vectorSecret = dest.chroma.chromaSecretName || 'oss/chroma';
      this.loadChunking(dest.chroma.chunking);
    } else if (dest?.pgvector) {
      this.destType = 'pgvector';
      this.vectorTable = dest.pgvector.tableName || '';
      this.vectorSchema = dest.pgvector.schemaName || 'public';
      this.embeddingSecret = dest.pgvector.embeddingSecretName || 'oss/embedding';
      this.vectorSecret = dest.pgvector.postgresSecretName || 'oss/pgvector';
      this.loadChunking(dest.pgvector.chunking);
    }

    // A saved preset pipeline: ask the preset endpoint once (read-only) to
    // restore the class chips, review notes and unclassified names.
    if (this.selectedPreset && this.sourceType === 'csv') {
      this.refreshPresetClasses();
    }
  }

  private loadChunking(chunking: any): void {
    if (!chunking) return;
    this.chunkStrategy = chunking.strategy || 'recursive';
    this.chunkSize = chunking.chunkSize || 500;
    this.chunkOverlap = chunking.chunkOverlap || 50;
  }

  loadPgSchemas(): void {
    this.searchService.getPostgresSchemas(this.pgDbName).subscribe({
      next: (schemas) => {
        this.pgSchemas = schemas;
        if (schemas.length > 0 && !this.pgSchema) {
          this.pgSchema = schemas.includes('public') ? 'public' : schemas[0];
          this.loadPgTables();
        }
      },
      error: () => { this.pgSchemas = []; }
    });
  }

  loadPgTables(): void {
    if (!this.pgSchema) return;
    this.searchService.getPostgresTables(this.pgDbName, this.pgSchema).subscribe({
      next: (tables) => { this.pgTables = tables; },
      error: () => { this.pgTables = []; }
    });
  }

  onPgSchemaChange(): void {
    this.pgTable = '';
    this.loadPgTables();
  }

  onVectorSchemaChange(): void {
    this.vectorTable = '';
    this.pgSchema = this.vectorSchema;
    this.loadVectorTables();
  }

  loadVectorTables(): void {
    if (!this.vectorSchema) return;
    this.searchService.getPostgresTables(this.pgDbName || 'datris', this.vectorSchema, true).subscribe({
      next: (tables) => { this.pgTables = tables; },
      error: () => { this.pgTables = []; }
    });
  }

  loadMongoCollections(): void {
    this.searchService.getMongoCollections(this.mongoDbName).subscribe({
      next: (collections) => { this.mongoCollections = collections; },
      error: () => { this.mongoCollections = []; }
    });
  }

  isUnstructured(): boolean {
    return this.sourceType === 'unstructured';
  }

  isVectorDest(): boolean {
    return ['qdrant', 'weaviate', 'milvus', 'chroma', 'pgvector'].includes(this.destType);
  }

  getDefaultVectorSecret(): string {
    const defaults: Record<string, string> = {
      qdrant: 'oss/qdrant', weaviate: 'oss/weaviate', milvus: 'oss/milvus',
      chroma: 'oss/chroma', pgvector: 'oss/pgvector'
    };
    return defaults[this.destType] || '';
  }

  /** True when the structured destination is installed on this instance.
   *  FAIL-OPEN: an unknown availability list (call pending or failed) enables
   *  everything — a blip must never hide options. Only the six structured
   *  destinations are gated; other types always return true. Scratch is never
   *  advertised by /api/v1/destinations/available — it writes to the built-in
   *  object store, the same store the objectstore probe checks — so it follows
   *  objectstore's availability. */
  isDestAvailable(name: string): boolean {
    if (this.availableDestinations === null) return true;
    if (name === 'scratch') return this.availableDestinations.includes('objectstore');
    const structured = ['mongodb', 'postgres', 'objectstore', 'snowflake', 'databricks', 'sqlserver'];
    if (!structured.includes(name)) return true;
    return this.availableDestinations.includes(name);
  }

  /** The currently selected destination is structured but not installed.
   *  We deliberately do NOT auto-switch the selection (e.g. when editing a
   *  pipeline whose destination was uninstalled) — keep it selected and let
   *  the user decide. */
  selectedDestUnavailable(): boolean {
    return !this.isDestAvailable(this.destType);
  }

  onDestTypeChange(): void {
    this.vectorSecret = this.getDefaultVectorSecret();
    if (this.destType === 'pgvector') {
      this.loadPgSchemas();
      if (this.vectorSchema) {
        this.pgSchema = this.vectorSchema;
        this.loadVectorTables();
      }
    }
  }

  onSourceTypeChange(): void {
    this.headerAdjusted = false;
    if (this.sourceType === 'json') {
      this.schemaFields = [wizardField({ name: '_json' })];
      // JSON can't go to PostgreSQL, Snowflake, Databricks, or Object Store
      // (SQL Server takes it: the document lands in one _json column)
      if (this.destType === 'postgres' || this.destType === 'snowflake' || this.destType === 'databricks' || this.destType === 'objectstore') {
        this.destType = 'mongodb';
      }
    } else if (this.sourceType === 'xml') {
      this.schemaFields = [wizardField({ name: '_xml' })];
      // XML can go to PostgreSQL or vector stores
      if (this.destType === 'objectstore' || this.destType === 'kafka' || this.destType === 'activemq' || this.destType === 'restendpoint' || this.destType === 'mongodb') {
        this.destType = 'postgres';
      }
    } else if (this.sourceType === 'csv') {
      this.schemaFields = [wizardField({})];
    }
    this.resetPresetForNewSchema();
    // For unstructured, destination must be a vector DB
    if (this.sourceType === 'unstructured') {
      if (!this.isVectorDest()) {
        this.destType = 'pgvector';
      }
      this.onDestTypeChange();
    }
  }

  onTapSelected(tapName: string): void {
    const tap = this.taps.find(t => t.name === tapName);
    if (!tap) return;

    // Derive pipeline name from tap name if not set
    if (!this.pipelineName.trim()) {
      this.pipelineName = tapName.replace(/-tap$/, '') + '-pipeline';
    }

    const dataType = tap.lastTestRunDataType || tap.lastRunDataType || '';
    const columns = tap.lastTestRunColumns || tap.lastRunColumns || [];

    // Map tap data type to pipeline source type
    if (dataType === 'csv') {
      this.sourceType = 'csv';
      if (columns.length > 0) {
        this.schemaFields = columns.map((name: string) => wizardField({ name }));
      }
    } else if (dataType === 'json') {
      this.sourceType = 'json';
      this.schemaFields = [wizardField({ name: '_json' })];
    } else if (dataType === 'xml') {
      this.sourceType = 'xml';
      this.schemaFields = [wizardField({ name: '_xml' })];
    }

    this.sampleFileDetected = true;
    this.onSourceTypeChange();
    // Restore columns after onSourceTypeChange resets them for csv
    if (dataType === 'csv' && columns.length > 0) {
      this.schemaFields = columns.map((name: string) => wizardField({ name }));
      this.resetPresetForNewSchema();
    }
  }

  getColumnPreview(): string {
    const names = this.schemaFields.filter(f => f.name).map(f => f.name);
    if (names.length <= 5) return names.join(', ');
    return names.slice(0, 5).join(', ') + ', ...';
  }

  onCatalogChange(value: string): void {
    this.catalogError = '';
    // Restricted users cannot create catalogs; there is no inline input.
    if (this.restricted && value === '__new__') {
      this.showNewCatalog = false;
      this.catalog = '';
      return;
    }
    if (value === '__new__') {
      this.showNewCatalog = true;
      this.newCatalogName = '';
      this.newCatalogError = '';
      this.catalog = '';
    } else {
      this.showNewCatalog = false;
      this.newCatalogError = '';
    }
  }

  confirmNewCatalog(): void {
    const name = sanitizeCatalogName(this.newCatalogName);
    if (!name) return;
    // Uncataloged and All (any case) are reserved: the server refuses them.
    const reserved = reservedCatalogName(name);
    if (reserved) {
      this.newCatalogName = name;
      this.newCatalogError = reserved;
      return;
    }
    // A case-only twin of an existing catalog would create a second catalog
    // (names are case-sensitive). An exact match just selects the existing one.
    const caseTwin = findCaseTwin(name, this.availableCatalogs);
    if (caseTwin) {
      this.newCatalogName = name;
      this.newCatalogError = caseTwinMessage(caseTwin);
      return;
    }
    this.newCatalogError = '';
    this.catalog = name;
    if (!this.availableCatalogs.includes(name)) {
      this.availableCatalogs.push(name);
      this.availableCatalogs.sort();
    }
    this.showNewCatalog = false;
    this.newCatalogName = '';
  }

  onPipelineSourceChange(): void {
    if (this.pipelineSource === 'file') {
      this.selectedTapName = '';
      this.sampleFileDetected = false;
      this.sourceType = 'csv';
      this.schemaFields = [wizardField({})];
      this.resetPresetForNewSchema();
    } else if (this.pipelineSource === 'manual') {
      this.selectedTapName = '';
      this.sampleFileDetected = true; // skip file upload requirement, user defines everything by hand
      this.sourceType = 'csv';
      this.schemaFields = [wizardField({})];
      this.resetPresetForNewSchema();
    }
  }

  addField(): void {
    this.schemaFields.push(wizardField({}));
    this.onPresetFieldsChanged();
  }

  // --- Field protection -------------------------------------------------------

  /** Key Fields list for the active destination's key list (case-insensitive). */
  private activeKeyFields(): string[] {
    switch (this.destType) {
      case 'postgres': return this.pgKeyFields;
      case 'mongodb': return this.mongoKeyFields;
      case 'snowflake': return this.sfKeyFields;
      case 'databricks': return this.dbxKeyFields;
      case 'sqlserver': return this.mssqlKeyFields;
      case 'objectstore': return this.osFormat === 'iceberg' && this.osWriteMode === 'merge' ? this.osKeyFields : [];
      default: return [];
    }
  }

  /** True when a source field is chosen under the destination's Key Fields:
   *  the server allows only hmac on a key column. */
  isKeyField(name: string): boolean {
    const n = (name || '').trim().toLowerCase();
    return !!n && this.activeKeyFields().some(k => (k || '').toLowerCase() === n);
  }

  /** Protect method of the source field with this name (case-insensitive). */
  private protectMethodOf(name: string): string {
    const n = (name || '').trim().toLowerCase();
    const f = this.schemaFields.find(s => (s.name || '').trim().toLowerCase() === n);
    return f?.protect?.method || '';
  }

  /** Fields offered under Key Fields on the destination step: MongoDB keys on
   *  source fields, the other destinations on destination-schema columns. A
   *  field protected with anything but hmac cannot be a key, so it is left out. */
  get keyFieldCandidates(): SchemaField[] {
    const list = this.destType === 'mongodb' ? this.schemaFields : this.destSchemaFields;
    return list.filter(f => {
      const m = this.protectMethodOf(f.name);
      return !m || m === 'hmac';
    });
  }

  /** Type guard for a protect choice: hmac/mask/redact need a string field and a
   *  key column takes only hmac. An invalid choice resets to None with a reason. */
  onProtectChange(field: SchemaField, model?: { control: { setValue(value: any, options?: any): void } }): void {
    if (!field.protect) field.protect = { method: '', preserve: null };
    const method = field.protect.method || '';
    field.protectError = '';
    const problem = this.protectProblem(field, method);
    if (problem) {
      field.protectError = problem;
      field.protect = { method: '', preserve: null };
      // Called from the select's (ngModelChange): the bound value goes '' -> ''
      // as far as change detection can tell, so ngModel would never write the
      // reset back and the select would keep showing the refused method.
      // Push '' through the form control so the select shows None, without
      // re-emitting ngModelChange (that would re-enter here and clear the error).
      model?.control.setValue('', { emitViewToModelChange: false });
      return;
    }
    if (method !== 'mask') field.protect.preserve = null;
    if (method) field.presetExempt = false;
  }

  /** Why a protect method is refused for a field ('' when it is allowed):
   *  hmac/mask/redact need a string field and a key column takes only hmac. */
  protectProblem(field: SchemaField, method: string): string {
    if (method && STRING_ONLY_METHODS.includes(method) && field.type !== 'string') {
      return `${method} applies only to string fields; ${field.name || 'this field'} is ${field.type}.`;
    }
    if (method && method !== 'hmac' && this.isKeyField(field.name)) {
      return `${field.name} is a key field; key fields can only use hmac.`;
    }
    return '';
  }

  /** Re-run the protect check after a type change on a protected field. */
  onFieldTypeChange(field: SchemaField): void {
    if (field.protect?.method) this.onProtectChange(field);
    else field.protectError = '';
  }

  /** Ask the classifier for suggestions. Sends field names and types only. */
  suggestProtection(): void {
    const fields = this.schemaFields
      .filter(f => f.name && f.name.trim())
      .map(({ name, type }) => ({ name, type }));
    if (fields.length === 0) return;
    this.suggestingProtection = true;
    this.error = '';
    this.pipelineService.suggestFieldProtection(fields).subscribe({
      next: (resp: any) => {
        const byName = new Map<string, any>();
        for (const s of (resp?.fields || [])) {
          if (s?.name) byName.set(String(s.name).toLowerCase(), s);
        }
        for (const f of this.schemaFields) {
          const s = byName.get((f.name || '').trim().toLowerCase());
          if (!s || !s.suggested || !s.suggested.method) continue;
          if (!f.protect) f.protect = { method: '', preserve: null };
          // Guard the suggestion up front (as on a scratch copy): a refused one is
          // shown with its reason but is never applied and offers no Keep.
          const problem = this.protectProblem(f, s.suggested.method);
          if (problem) {
            f.suggested = {
              method: '', preserve: null, reason: s.reason || '', applied: false,
              refused: { method: s.suggested.method, problem }
            };
            continue;
          }
          const empty = !f.protect.method;
          f.suggested = {
            method: s.suggested.method,
            preserve: s.suggested.method === 'mask' ? (s.suggested.preserve ?? null) : null,
            reason: s.reason || '',
            applied: empty
          };
          if (empty) {
            f.protect = { method: f.suggested.method, preserve: f.suggested.preserve ?? null };
            f.protectError = '';
          }
        }
        this.suggestingProtection = false;
      },
      error: (err: any) => {
        this.error = 'Protection suggestions failed: ' + httpErrorText(err);
        this.suggestingProtection = false;
      }
    });
  }

  /** True when the preset select is offered: delimited (CSV) sources only. */
  presetAvailable(): boolean {
    return this.sourceType === 'csv';
  }

  /** Names and types of the named schema fields (never data or wizard state). */
  private presetRequestFields(): Array<{ name: string; type: string }> {
    return this.schemaFields
      .filter(f => f.name && f.name.trim())
      .map(({ name, type }) => ({ name: name.trim(), type }));
  }

  private presetEntriesByName(resp: any): Map<string, any> {
    const byName = new Map<string, any>();
    for (const e of (resp?.fields || [])) {
      if (e?.name) byName.set(String(e.name).toLowerCase(), e);
    }
    return byName;
  }

  private setPresetResult(resp: any): void {
    this.presetResult = {
      fields: Array.isArray(resp?.fields) ? resp.fields : [],
      unclassified: Array.isArray(resp?.unclassified) ? resp.unclassified : [],
      review: Array.isArray(resp?.review) ? resp.review : []
    };
  }

  /** Run the chosen preset: every recognised field the user has not set gets
   *  the preset's method through the same guard as suggestions; a field the
   *  user already set, or exempted, keeps its value and gets a "preset
   *  proposes" marker; a proposal the guard refuses is shown as not applied
   *  with the reason. */
  applyPreset(): void {
    const preset = this.selectedPreset;
    const fields = this.presetRequestFields();
    if (!preset || fields.length === 0 || !this.presetAvailable()) return;
    const seq = ++this.presetSeq;
    const signature = this.presetSignature(preset, fields);
    this.applyingPreset = true;
    this.error = '';
    this.pipelineService.presetFieldProtection(preset, fields).subscribe({
      next: (resp: any) => {
        if (seq !== this.presetSeq) return;
        this.applyingPreset = false;
        this.setPresetResult(resp);
        this.presetApplied = true;
        this.presetUnavailable = null;
        this.lastPresetSignature = signature;
        const byName = this.presetEntriesByName(resp);
        for (const f of this.schemaFields) {
          const e = byName.get((f.name || '').trim().toLowerCase());
          f.presetClass = e?.class || null;
          if (!e) continue;
          const method = e.method && e.method !== 'none' ? String(e.method) : '';
          if (!method) continue;
          if (!f.protect) f.protect = { method: '', preserve: null };
          const preserve = method === 'mask' ? (e.preserve ?? null) : null;
          const problem = this.protectProblem(f, method);
          if (problem) {
            f.suggested = {
              method: '', preserve: null, reason: e.reason || '', applied: false,
              refused: { method, problem }, preset: true
            };
            continue;
          }
          if (f.protect.method) {
            const same = f.protect.method === method && (f.protect.preserve ?? null) === preserve;
            f.suggested = same ? null : { method, preserve, reason: e.reason || '', applied: false, preset: true };
            continue;
          }
          if (f.presetExempt) {
            // A deliberate None: stays None and exempt; Keep still adopts the proposal.
            f.suggested = { method, preserve, reason: e.reason || '', applied: false, preset: true };
            continue;
          }
          f.protect = { method, preserve };
          f.protectError = '';
          f.suggested = null;
        }
        // A name or type changed while Apply was in flight: re-read the classes.
        if (this.presetSignature(preset, this.presetRequestFields()) !== signature) this.refreshPresetClasses();
      },
      error: (err: any) => {
        if (seq !== this.presetSeq) return;
        this.error = 'Preset failed: ' + httpErrorText(err);
        this.applyingPreset = false;
      }
    });
  }

  private presetSignature(preset: string, fields: Array<{ name: string; type: string }>): string {
    return JSON.stringify([preset, fields]);
  }

  /** Read-only preset call: restore chips, review notes and unclassified
   *  names (on reopen, field add, field-name commit, or Retry). Saved methods
   *  and exemptions are never changed. Skipped when the request would be the
   *  same as the last one, unless forced (Retry). A failure keeps the last
   *  result and the preset's state, and only marks the classes unavailable. */
  refreshPresetClasses(force = false): void {
    const preset = this.selectedPreset;
    const fields = this.presetRequestFields();
    if (!preset || fields.length === 0 || !this.presetAvailable()) return;
    if (this.applyingPreset) return;  // the Apply response covers it
    const signature = this.presetSignature(preset, fields);
    if (!force && signature === this.lastPresetSignature) return;
    this.lastPresetSignature = signature;
    const seq = ++this.presetSeq;
    this.pipelineService.presetFieldProtection(preset, fields).subscribe({
      next: (resp: any) => {
        if (seq !== this.presetSeq) return;
        this.setPresetResult(resp);
        this.presetUnavailable = null;
        const byName = this.presetEntriesByName(resp);
        for (const f of this.schemaFields) {
          f.presetClass = byName.get((f.name || '').trim().toLowerCase())?.class || null;
        }
      },
      error: (err: any) => {
        if (seq !== this.presetSeq) return;
        this.presetUnavailable = httpErrorText(err);
        this.lastPresetSignature = null;  // the next change tries again
      }
    });
  }

  /** The preset is in play (and is saved when enforced): applied in this
   *  session, or loaded from the saved pipeline. Choosing it in the select
   *  alone does not enforce it, and a failed refresh does not end it. */
  presetActive(): boolean {
    return !!this.selectedPreset && this.presetAvailable()
      && (this.presetApplied || this.selectedPreset === this.loadedPresetId);
  }

  /** The preset select changed: a previous Apply no longer counts and its
   *  result goes; the saved preset, if reselected, is re-read. */
  onPresetSelectChange(): void {
    this.presetApplied = false;
    this.clearPresetResult();
    if (this.presetActive()) this.refreshPresetClasses();
  }

  private clearPresetResult(): void {
    this.presetSeq++;
    this.lastPresetSignature = null;
    this.presetResult = null;
    this.presetUnavailable = null;
    this.applyingPreset = false;
    for (const f of this.schemaFields) f.presetClass = null;
  }

  /** A field was added or its name committed: refresh the class chips while a
   *  preset is in play (skipped when names and types are unchanged). */
  onPresetFieldsChanged(): void {
    if (this.presetActive()) this.refreshPresetClasses();
  }

  /** The schema was replaced (source type, sample file, tap, regenerate):
   *  the last preset result no longer describes it and an in-flight response
   *  is dropped. A preset chosen in this session goes; a saved preset (edit
   *  mode) stays and is re-read. */
  private resetPresetForNewSchema(): void {
    this.presetApplied = false;
    this.clearPresetResult();
    // A deselected preset stays deselected; an in-session choice in edit mode
    // goes back to the saved one.
    if (!this.isEditMode) this.selectedPreset = null;
    else if (this.selectedPreset && this.selectedPreset !== this.loadedPresetId) this.selectedPreset = this.loadedPresetId;
    // The new field objects carry no exemption: in edit mode the saved
    // exemptions are matched by name again, and the rest reported as stale.
    this.staleExemptNames = [];
    if (this.isEditMode) this.markLoadedExemptions();
    if (this.presetActive()) this.refreshPresetClasses();
  }

  /** Mark the fields named by the saved presetExempt; names matching no
   *  field are listed as stale (dropped on save). */
  private markLoadedExemptions(): void {
    this.staleExemptNames = [];
    for (const f of this.schemaFields) f.presetExempt = false;
    for (const x of this.loadedExemptNames) {
      const f = this.namedField(x);
      if (f) f.presetExempt = true;
      else this.staleExemptNames.push(x);
    }
  }

  private namedField(name: string): SchemaField | undefined {
    const n = (name || '').trim().toLowerCase();
    return n ? this.schemaFields.find(f => (f.name || '').trim().toLowerCase() === n) : undefined;
  }

  /** Names saved as presetExempt: exempt fields that are named and have no
   *  method. A name matching a saved exemption keeps its saved spelling and
   *  order; others follow in schema order. */
  get effectiveExemptNames(): string[] {
    const fields = this.schemaFields.filter(f => f.presetExempt && f.name && f.name.trim() && !f.protect?.method);
    const loadedIdx = (f: SchemaField) => this.loadedExemptNames
      .findIndex(x => x.trim().toLowerCase() === f.name.trim().toLowerCase());
    return fields
      .map((f, i) => ({ f, i, li: loadedIdx(f) }))
      .sort((a, b) => (a.li < 0 ? 1e6 + a.i : a.li) - (b.li < 0 ? 1e6 + b.i : b.li))
      .map(({ f, li }) => li >= 0 ? this.loadedExemptNames[li] : f.name.trim());
  }

  /** Exempt fields the preset does not recognise (no class): saved under
   *  presetExempt but without a visible Exempt toggle, so listed. */
  get exemptUnclassifiedNames(): string[] {
    if (!this.presetActive()) return [];
    return this.schemaFields
      .filter(f => f.presetExempt && f.name && f.name.trim() && !f.protect?.method && !f.presetClass)
      .map(f => f.name.trim());
  }

  /** Edit mode: the saved preset is no longer active, so saving removes it. */
  presetRemovalNotice(): boolean {
    return !!this.loadedPresetId && !this.presetActive() && this.presetAvailable();
  }

  /** Recognised fields set to None and not exempt: the server refuses the
   *  save while the preset is enforced, so they are listed as a hint. */
  get uncoveredPresetFields(): string[] {
    if (!this.presetActive() || !this.enforcePreset) return [];
    return this.schemaFields
      .filter(f => f.name && f.name.trim() && f.presetClass && !f.protect?.method && !f.presetExempt)
      .map(f => f.name.trim());
  }

  isExempt(field: SchemaField): boolean {
    return !!field.presetExempt;
  }

  /** The Exempt toggle shows when the preset is enforced and a classified
   *  field is set to None. */
  showExempt(field: SchemaField): boolean {
    return this.presetActive() && this.enforcePreset
      && !!field.presetClass && !field.protect?.method;
  }

  toggleExempt(field: SchemaField): void {
    field.presetExempt = !field.presetExempt;
  }

  presetLabel(value: string | null): string {
    return this.presets.find(p => p.value === value)?.label || value || '';
  }

  /** Keep a suggestion. When Suggest already filled protect, only the marker
   *  goes; when the user had a different value, Keep adopts the suggestion
   *  (through the same type guard) and then removes the marker. If the guard
   *  refuses it (the field or key fields changed since Suggest), the user's
   *  prior value stays and the reason is shown. */
  keepSuggestion(index: number): void {
    const f = this.schemaFields[index];
    if (!f || !f.suggested) return;
    if (!f.suggested.applied && f.suggested.method) {
      const prior: FieldProtect = { method: f.protect?.method || '', preserve: f.protect?.preserve ?? null };
      f.protect = { method: f.suggested.method, preserve: f.suggested.preserve ?? null };
      this.onProtectChange(f);
      if (!f.protect.method && prior.method) f.protect = prior;  // protectError stays set
    }
    f.suggested = null;
  }

  /** Clear a suggestion: the marker goes, and so does the protect value when the
   *  suggestion is what set it (a value the user chose before Suggest stays). */
  clearSuggestion(index: number): void {
    const f = this.schemaFields[index];
    if (!f) return;
    if (f.suggested?.applied) {
      f.protect = { method: '', preserve: null };
      f.protectError = '';
    }
    f.suggested = null;
  }

  /** A source field as it goes into the saved config: protect only when set,
   *  preserve only when not null; wizard-only state is stripped. */
  private configField(f: SchemaField): any {
    const out: any = { name: f.name, type: f.type };
    const method = f.protect?.method;
    if (method) {
      out.protect = { method };
      if (method === 'mask' && f.protect?.preserve) out.protect.preserve = f.protect.preserve;
    }
    return out;
  }

  removeField(index: number): void {
    const [removed] = this.schemaFields.splice(index, 1);
    // Prune the last preset result locally (no endpoint call).
    const n = (removed?.name || '').trim().toLowerCase();
    if (n && this.presetResult && !this.namedField(n)) {
      this.presetResult = {
        ...this.presetResult,
        fields: this.presetResult.fields.filter(e => String(e?.name || '').toLowerCase() !== n),
        unclassified: this.presetResult.unclassified.filter(x => String(x || '').toLowerCase() !== n)
      };
    }
  }

  removeDestField(index: number): void {
    this.destSchemaFields.splice(index, 1);
  }

  onSampleFileSelected(event: Event): void {
    const input = event.target as HTMLInputElement;
    if (input.files && input.files.length > 0) {
      this.sampleFile = input.files[0];
      this.analyzeSampleFile();
    }
  }

  onFileSelected(event: Event): void {
    const input = event.target as HTMLInputElement;
    if (input.files && input.files.length > 0) {
      this.schemaFile = input.files[0];
    }
  }

  onSchemaFileSelected(event: Event): void {
    const input = event.target as HTMLInputElement;
    if (input.files && input.files.length > 0) {
      const file = input.files[0];
      // The schema name stays what it was until the server has stored the
      // file, so the wizard never saves a pipeline naming a refused file. A
      // later choice supersedes this one: an earlier request's answer is ignored.
      const seq = ++this.schemaUploadSeq;
      this.schemaUploading = true;
      this.clearSchemaUploadError();
      this.pipelineService.uploadConfigFile(file, 'validation-schema').subscribe({
        next: (resp) => {
          if (seq !== this.schemaUploadSeq) return;
          this.schemaUploading = false;
          this.dqValidationSchema = resp?.filename || file.name;
          this.schemaUploadedName = this.dqValidationSchema;
        },
        error: (err) => {
          if (seq !== this.schemaUploadSeq) return;
          this.schemaUploading = false;
          this.schemaUploadError = 'Failed to upload validation schema: ' + httpErrorExplanation(err, 'the server did not store the file');
          this.error = this.schemaUploadError;
          try { input.value = ''; } catch { /* not a file input */ }
        }
      });
    }
  }

  /** Clear the last upload refusal (and the page error, if it is still that refusal). */
  private clearSchemaUploadError(): void {
    if (this.schemaUploadError && this.error === this.schemaUploadError) this.error = '';
    this.schemaUploadError = '';
  }

  loadSampleFileForSchema(): void {
    if (!this.sampleFile) return;
    const reader = new FileReader();
    reader.onload = () => {
      this.dqSampleData = reader.result as string;
    };
    reader.readAsText(this.sampleFile);
  }

  generateValidationSchema(): void {
    if (!this.dqSchemaName.trim()) {
      this.dqGenerateError = 'Schema name is required';
      return;
    }
    if (!this.dqSampleData.trim()) {
      this.dqGenerateError = 'Sample data is required';
      return;
    }
    const schemaType = this.sourceType === 'xml' ? 'xsd' : 'json-schema';
    this.dqGenerating = true;
    this.dqGenerateError = '';
    this.pipelineService.generateValidationSchema(schemaType, this.dqSchemaName.trim(), this.dqSampleData).subscribe({
      next: (resp) => {
        this.dqValidationSchema = resp.filename;
        this.dqGenerating = false;
      },
      error: (err) => {
        this.dqGenerateError = 'Failed to generate schema: ' + httpErrorExplanation(err);
        this.dqGenerating = false;
      }
    });
  }

  detectSourceType(filename: string): string {
    const ext = filename.split('.').pop()?.toLowerCase() || '';
    const unstructuredExts = ['pdf', 'doc', 'docx', 'pptx', 'ppt', 'xlsx', 'html', 'htm', 'txt', 'md', 'epub', 'eml', 'msg', 'rtf'];
    if (ext === 'csv' || ext === 'tsv') return 'csv';
    if (ext === 'json' || ext === 'ndjson') return 'json';
    if (ext === 'xml') return 'xml';
    if (unstructuredExts.includes(ext)) return 'unstructured';
    return 'csv';
  }

  getFileExtension(filename: string): string {
    return filename.split('.').pop()?.toLowerCase() || '';
  }

  analyzeSampleFile(): void {
    if (!this.sampleFile) return;

    const filename = this.sampleFile.name;
    const detectedType = this.detectSourceType(filename);
    this.sourceType = detectedType;
    this.sampleFileDetected = true;

    // Set source-specific defaults from file
    if (detectedType === 'csv') {
      const ext = this.getFileExtension(filename);
      if (ext === 'tsv') this.csvDelimiter = '\t';
    } else if (detectedType === 'unstructured') {
      this.unstructuredExtension = this.getFileExtension(filename);
      this.destType = 'pgvector';
      this.onDestTypeChange();
      this.onSourceTypeChange();
      return; // No schema generation for unstructured
    }

    this.onSourceTypeChange();

    // For structured files, call schema generation
    if (detectedType === 'csv' || detectedType === 'json' || detectedType === 'xml') {
      this.generatingSchema = true;
      this.error = '';

      this.pipelineService.generateSchema(
        this.sampleFile, this.pipelineName.trim() || 'temp_schema_detect',
        detectedType === 'csv' ? this.csvDelimiter : undefined,
        detectedType === 'csv' ? this.csvHeader : undefined
      ).subscribe({
        next: (response: any) => {
          if (response.source?.schemaProperties?.fields) {
            this.schemaFields = response.source.schemaProperties.fields.map((f: any) => wizardField(f));
            this.resetPresetForNewSchema();
          }
          this.valuesWithheld = response?.valuesWithheld === true;
          this.aiDeclined = response?.aiDeclined === true;
          this.applyGeneratedHeader(response);
          this.generatingSchema = false;
        },
        error: (err: any) => {
          this.error = 'Schema generation failed: ' + httpErrorText(err);
          this.generatingSchema = false;
        }
      });
    }
  }

  generateSchema(): void {
    if (!this.schemaFile || !this.pipelineName) return;
    this.generatingSchema = true;
    this.error = '';

    this.pipelineService.generateSchema(
      this.schemaFile, this.pipelineName,
      this.sourceType === 'csv' ? this.csvDelimiter : undefined,
      this.sourceType === 'csv' ? this.csvHeader : undefined
    ).subscribe({
      next: (response: any) => {
        if (response.source?.schemaProperties?.fields) {
          this.schemaFields = response.source.schemaProperties.fields.map((f: any) => wizardField(f));
          this.resetPresetForNewSchema();
        }
        this.valuesWithheld = response?.valuesWithheld === true;
        this.aiDeclined = response?.aiDeclined === true;
        this.applyGeneratedHeader(response);
        this.generatingSchema = false;
      },
      error: (err: any) => {
        this.error = 'Schema generation failed: ' + httpErrorText(err);
        this.generatingSchema = false;
      }
    });
  }

  nextStep(): void {
    this.error = '';
    if (this.step === 1 && !this.pipelineName.trim()) {
      this.error = 'Pipeline name is required';
      return;
    }
    if (this.step === 1 && this.restricted && !this.catalog) {
      this.catalogError = this.availableCatalogs.length ? 'Choose a catalog' : 'No catalog you can edit';
      this.error = this.catalogError;
      return;
    }
    if (this.step === 1 && this.generatingSchema) {
      this.error = 'Please wait for the file analysis to complete';
      return;
    }
    if (this.step === 1 && !this.isEditMode && this.pipelineSource === 'file' && !this.sampleFileDetected) {
      this.error = 'Please upload a sample file to continue';
      return;
    }
    if (this.step === 1 && !this.isEditMode && this.pipelineSource === 'tap' && !this.selectedTapName) {
      this.error = 'Please select a tap to continue';
      return;
    }

    // Validate step 2 — source configuration
    if (this.step === 2) {
      if (this.sourceType === 'csv' && !this.csvDelimiter.trim()) {
        this.error = 'CSV delimiter is required';
        return;
      }
    }

    // Validate step 3 — source schema
    if (this.step === 3 && this.sourceType === 'csv') {
      if (this.schemaFields.length === 0 || this.schemaFields.every(f => !f.name.trim())) {
        this.error = 'At least one field with a name is required';
        return;
      }
      const blank = this.schemaFields.find(f => !f.name.trim());
      if (blank) {
        this.error = 'All schema fields must have a name — remove empty fields or fill in their names';
        return;
      }
    }

    // Validate step 4 — preprocessor
    if (this.step === 4 && this.usePreprocessor) {
      if (!this.ppEndpoint.trim()) {
        this.error = 'Endpoint URL is required when preprocessor is enabled';
        return;
      }
      if (!this.isValidUrl(this.ppEndpoint)) {
        this.error = 'Preprocessor endpoint must be a valid URL (e.g., http://service:8080/preprocess)';
        return;
      }
    }

    // Validate step 5 — data quality
    if (this.step === 5) {
      if (this.dqValidateHeader && (this.sourceType === 'json' || this.sourceType === 'xml') && !this.dqValidationSchema.trim()) {
        this.error = 'A validation schema file is required when header validation is enabled for ' + this.sourceType.toUpperCase();
        return;
      }
      if (this.dqUseAiRule && !this.dqAiInstruction.trim()) {
        this.error = 'An AI instruction is required when AI Rule is enabled';
        return;
      }
    }

    // Step 6 — transformation (no required fields, instruction is optional)

    // Validate step 7 — destination schema
    if (this.step === 7 && this.sourceType === 'csv') {
      if (this.destSchemaFields.length === 0 || this.destSchemaFields.every(f => !f.name.trim())) {
        this.error = 'At least one field with a name is required in the destination schema';
        return;
      }
      const blank = this.destSchemaFields.find(f => !f.name.trim());
      if (blank) {
        this.error = 'All destination schema fields must have a name — remove empty fields or fill in their names';
        return;
      }
    }

    // Validate step 8 — destination
    if (this.step === 8) {
      if (this.destType === 'postgres') {
        if (!this.pgDbName.trim()) { this.error = 'Database name is required'; return; }
        if (!this.pgSchema.trim()) { this.error = 'Schema is required'; return; }
        if (!this.pgTable.trim()) { this.error = 'Table name is required'; return; }
      } else if (this.destType === 'mongodb') {
        if (!this.mongoDbName.trim()) { this.error = 'Database name is required'; return; }
        if (!this.mongoTable.trim()) { this.error = 'Collection name is required'; return; }
      } else if (this.destType === 'snowflake') {
        if (!this.sfCredentialsSecret.trim()) { this.error = 'Credentials secret is required for Snowflake'; return; }
        if (!this.sfWarehouse.trim()) { this.error = 'Warehouse is required'; return; }
        if (!this.sfDbName.trim()) { this.error = 'Database name is required'; return; }
        if (!this.sfSchema.trim()) { this.error = 'Schema is required'; return; }
        if (!this.sfTable.trim()) { this.error = 'Table name is required'; return; }
      } else if (this.destType === 'databricks') {
        if (!this.dbxCredentialsSecret.trim()) { this.error = 'Credentials secret is required for Databricks'; return; }
        // Warehouse is optional: blank → the server uses the secret's 'warehouse' field.
        if (!this.dbxCatalog.trim()) { this.error = 'Catalog is required'; return; }
        if (!this.dbxSchema.trim()) { this.error = 'Schema is required'; return; }
        if (!this.dbxTable.trim()) { this.error = 'Table name is required'; return; }
      } else if (this.destType === 'sqlserver') {
        if (!this.mssqlCredentialsSecret.trim()) { this.error = 'Credentials secret is required for SQL Server'; return; }
        if (!this.mssqlDbName.trim()) { this.error = 'Database name is required'; return; }
        if (!this.mssqlSchema.trim()) { this.error = 'Schema is required'; return; }
        if (!this.mssqlTable.trim()) { this.error = 'Table name is required'; return; }
      } else if (this.destType === 'objectstore') {
        if (!this.osPrefix.trim()) { this.error = 'Key is required'; return; }
        if (this.osFormat === 'iceberg' && this.osWriteMode === 'merge' && this.osKeyFields.filter(k => k && k.trim()).length === 0) {
          this.error = (this.destSchemaFields.length > 0 && this.destSchemaFields[0].name)
            ? 'Key Fields are required for merge'
            : 'Key Fields are required for merge — set the destination schema first, then select them here'; return;
        }
        if (this.osProvider === 's3') {
          if (!this.osBucket.trim()) { this.error = 'Bucket is required when provider is S3'; return; }
          if (this.osEndpoint.trim() && this.osEndpoint.trim().toLowerCase().startsWith('http://')) {
            this.error = 'S3 endpoint must use https://'; return;
          }
        }
      } else if (this.destType === 'kafka') {
        if (!this.kafkaTopic.trim()) { this.error = 'Topic is required'; return; }
      } else if (this.destType === 'activemq') {
        if (!this.amqQueue.trim()) { this.error = 'Queue name is required'; return; }
      } else if (this.destType === 'restendpoint') {
        if (!this.restEndpointUrl.trim()) { this.error = 'Endpoint URL is required'; return; }
        if (!this.isValidUrl(this.restEndpointUrl)) { this.error = 'Endpoint must be a valid URL'; return; }
      } else if (this.destType === 'pgvector') {
        if (!this.vectorTable.trim()) { this.error = 'Collection name is required'; return; }
      } else if (this.destType === 'weaviate') {
        if (!this.vectorClassName.trim()) { this.error = 'Class name is required'; return; }
      } else if (this.destType === 'qdrant' || this.destType === 'milvus' || this.destType === 'chroma') {
        if (!this.vectorCollection.trim()) { this.error = 'Collection name is required'; return; }
      }
    }

    this.step++;

    // Skip schema (3), preprocessor (4), dq (5), transformation (6) for unstructured
    if (this.isUnstructured() && this.step >= 3 && this.step <= 7) {
      this.step = 8;
    }

    // Auto-profile when entering DQ step (5) if sample file exists
    if (this.step === 5 && this.sampleFileDetected && !this.dqProfileSummary) {
      this.autoProfileSampleFile();
    }

    // Initialize destination schema from source schema when entering step 7 (CSV only)
    if (this.step === 7 && this.sourceType === 'csv') {
      if (this.destSchemaFields.length === 0) {
        this.destSchemaFields = this.schemaFields
          .filter(f => f.name.trim())
          .map(f => ({ name: f.name, type: f.type }));
      }
    }

    // Skip destination schema (7) for non-CSV
    if (this.step === 7 && this.sourceType !== 'csv') {
      this.step = 8;
    }

    // Load metadata when entering destination step (8).
    // Db name is server-chosen (see /api/v1/version); only schemas/tables need lookup.
    if (this.step === 8) {
      this.loadPgSchemas();
      this.loadMongoCollections();
    }

  }

  prevStep(): void {
    this.step--;

    // Skip destination schema (7) for non-CSV going back
    if (this.step === 7 && this.sourceType !== 'csv') {
      this.step = 6;
    }

    // Skip transformation (6), dq (5), preprocessor (4), schema (3) for unstructured going back
    if (this.isUnstructured() && this.step >= 3 && this.step <= 7) {
      this.step = 2;
    }
  }

  private readonly TX_TRIM_TEXT = 'Trim leading/trailing whitespace from all columns.';
  private readonly TX_DEDUP_TEXT = 'Remove duplicate rows.';

  onTxCheckboxChange(): void {
    // Add or remove the checkbox text from the instruction
    let instruction = this.txAiInstruction;

    // Remove existing checkbox text first
    instruction = instruction.replace(this.TX_TRIM_TEXT, '').replace(this.TX_DEDUP_TEXT, '').trim();

    // Append checked items
    const additions: string[] = [];
    if (this.txTrimWhitespace) additions.push(this.TX_TRIM_TEXT);
    if (this.txDeduplicate) additions.push(this.TX_DEDUP_TEXT);

    if (additions.length > 0) {
      instruction = instruction ? instruction + ' ' + additions.join(' ') : additions.join(' ');
    }

    this.txAiInstruction = instruction;
  }


  isValidUrl(url: string): boolean {
    try {
      const u = new URL(url);
      return u.protocol === 'http:' || u.protocol === 'https:';
    } catch {
      return false;
    }
  }

  /** Adopt `csvAttributes.header: false` from a /pipeline/generate result
   * (line 1 is data, columns numbered) so the saved pipeline does not skip
   * its first data row. Never turns Header on; an absent flag changes nothing.
   * Called only by the handlers that replace the schema (step 1 sample
   * analysis, step 3 Generate Schema). */
  applyGeneratedHeader(response: any): void {
    if (response?.source?.fileAttributes?.csvAttributes?.header === false) {
      this.headerAdjusted = this.csvHeader;
      this.csvHeader = false;
    } else {
      this.headerAdjusted = false;
    }
  }

  autoProfileSampleFile(): void {
    if (!this.sampleFile || !this.pipelineName || this.sourceType === 'unstructured') return;
    this.pipelineService.generateSchema(
      this.sampleFile, this.pipelineName,
      this.sourceType === 'csv' ? this.csvDelimiter : undefined,
      this.sourceType === 'csv' ? this.csvHeader : undefined
    ).subscribe({
      next: (response: any) => {
        this.valuesWithheld = response?.valuesWithheld === true;
        this.profileAiDeclined = response?.aiDeclined === true;
        // Header is not adopted here: this call only summarises the sample and
        // must not override a Header choice the user made after step 1.
        if (response.source?.schemaProperties?.fields) {
          const fields = response.source.schemaProperties.fields;
          this.dqProfileSummary = 'Detected ' + fields.length + ' fields: ' +
            fields.map((f: any) => f.name + ' (' + f.type + ')').join(', ');
        }
      },
      error: () => { /* ignore profiling errors */ }
    });
  }

  isValidRegex(pattern: string): boolean {
    try {
      new RegExp(pattern);
      return true;
    } catch {
      return false;
    }
  }

  buildConfig(): any {
    const config: any = { name: this.pipelineName, source: {}, destination: {} };

    // Preprocessor
    if (this.usePreprocessor && this.ppEndpoint) {
      config.preprocessor = {
        endpoint: this.ppEndpoint,
        async: this.ppAsync,
        timeoutMs: this.ppTimeout
      };
      if (this.ppApiKey) { config.preprocessor.apiKey = this.ppApiKey; }
      if (this.ppBearerToken) {
        config.preprocessor.bearerToken = this.ppBearerToken;
      }
    }

    // Source
    if (this.sourceType === 'csv') {
      config.source.fileAttributes = {
        csvAttributes: { delimiter: this.csvDelimiter, encoding: this.csvEncoding, header: this.csvHeader }
      };
    } else if (this.sourceType === 'json') {
      config.source.fileAttributes = {
        jsonAttributes: { everyRowContainsObject: this.jsonEveryRow, encoding: 'UTF-8' }
      };
    } else if (this.sourceType === 'xml') {
      config.source.fileAttributes = {
        xmlAttributes: { everyRowContainsObject: this.xmlEveryRow, encoding: 'UTF-8' }
      };
    } else if (this.sourceType === 'unstructured') {
      config.source.fileAttributes = {
        unstructuredAttributes: { fileExtension: this.unstructuredExtension, preserveFilename: true }
      };
    }

    // Schema (not for unstructured)
    if (!this.isUnstructured()) {
      config.source.schemaProperties = {
        dbName: this.schemaDbName,
        fields: this.schemaFields.filter(f => f.name.trim()).map(f => this.configField(f))
      };
    }

    // Data Quality
    const dq: any = {};
    let hasDq = false;

    if (this.dqValidateHeader && this.sourceType === 'csv') {
      dq.validateFileHeader = true;
      hasDq = true;
    }
    if (this.dqValidationSchema && (this.sourceType === 'json' || this.sourceType === 'xml')) {
      dq.validationSchema = this.dqValidationSchema;
      hasDq = true;
    }
    if (this.dqUseAiRule && this.dqAiInstruction) {
      dq.aiRule = {
        instruction: this.dqAiInstruction,
        onFailureIsError: this.dqAiOnFailureIsError
      };
      hasDq = true;
    }
    if (hasDq) {
      config.dataQuality = dq;
    }

    // Field protection block: the loaded block is re-emitted unchanged (e.g.
    // purgeSource), with preset / presetExempt only when a preset is enforced
    // on a delimited source. No block at all when there is nothing to say.
    const protection: any = this.loadedProtection ? JSON.parse(JSON.stringify(this.loadedProtection)) : {};
    const hadExemptKey = 'presetExempt' in protection;
    delete protection.preset;
    delete protection.presetExempt;
    if (this.foreignPreset && !this.presetActive()) {
      // A preset id this build does not list: keep it exactly as saved.
      protection.preset = this.loadedProtection.preset;
      if (hadExemptKey) protection.presetExempt = this.loadedProtection.presetExempt;
    } else if (this.presetActive() && this.enforcePreset) {
      protection.preset = this.selectedPreset;
      const exempt = this.effectiveExemptNames;
      if (exempt.length > 0 || hadExemptKey) {
        protection.presetExempt = exempt;
      }
    }
    if (Object.keys(protection).length > 0) {
      config.protection = protection;
    }

    // Transformation
    if (this.txAiInstruction.trim()) {
      config.transformation = { aiTransformation: { instruction: this.txAiInstruction } };
    }

    // Destination Schema (CSV only — if fields were modified from source)
    if (this.sourceType === 'csv' && this.destSchemaFields.length > 0) {
      const destFields = this.destSchemaFields.filter(f => f.name.trim());
      if (destFields.length > 0) {
        config.destination.schemaProperties = {
          dbName: this.schemaDbName,
          fields: destFields
        };
      }
    }

    // Destination
    if (this.destType === 'postgres') {
      const pgDb: any = { dbName: sanitizeIdentifier(this.pgDbName), schema: sanitizeIdentifier(this.pgSchema), table: sanitizeIdentifier(this.pgTable), usePostgres: true, truncateBeforeWrite: this.dbTruncateBeforeWrite };
      const pgKeys = this.pgKeyFields.filter(k => k && k.trim());
      if (pgKeys.length > 0) pgDb.keyFields = pgKeys;
      config.destination.database = pgDb;
    } else if (this.destType === 'mongodb') {
      const mongoDb: any = { dbName: sanitizeIdentifier(this.mongoDbName), table: sanitizeIdentifier(this.mongoTable), useMongoDB: true, truncateBeforeWrite: this.dbTruncateBeforeWrite };
      const mongoKeys = this.mongoKeyFields.filter(k => k && k.trim());
      if (mongoKeys.length > 0) mongoDb.keyFields = mongoKeys;
      config.destination.database = mongoDb;
    } else if (this.destType === 'snowflake') {
      // Preserve case — Snowflake quotes identifiers (case-sensitive) and its
      // convention is uppercase; sanitizeIdentifier would lowercase them.
      const sfDb: any = {
        dbName: this.sfDbName.trim(),
        schema: this.sfSchema.trim(),
        table: this.sfTable.trim(),
        warehouse: this.sfWarehouse.trim(),
        credentialsSecret: this.sfCredentialsSecret.trim(),
        useSnowflake: true,
        truncateBeforeWrite: this.dbTruncateBeforeWrite
      };
      if (this.sfRole.trim()) sfDb.role = this.sfRole.trim();
      const sfKeys = this.sfKeyFields.filter(k => k && k.trim());
      if (sfKeys.length > 0) sfDb.keyFields = sfKeys;
      config.destination.database = sfDb;
    } else if (this.destType === 'databricks') {
      // Preserve case — Databricks backtick-quotes non-simple identifiers;
      // sanitizeIdentifier would lowercase them.
      const dbxDb: any = {
        dbName: this.dbxCatalog.trim(),
        schema: this.dbxSchema.trim(),
        table: this.dbxTable.trim(),
        credentialsSecret: this.dbxCredentialsSecret.trim(),
        useDatabricks: true,
        truncateBeforeWrite: this.dbTruncateBeforeWrite
      };
      if (this.dbxWarehouse.trim()) dbxDb.warehouse = this.dbxWarehouse.trim();
      const dbxKeys = this.dbxKeyFields.filter(k => k && k.trim());
      if (dbxKeys.length > 0) dbxDb.keyFields = dbxKeys;
      config.destination.database = dbxDb;
    } else if (this.destType === 'sqlserver') {
      // Preserve case — SQL Server bracket-quotes non-simple identifiers;
      // sanitizeIdentifier would lowercase them.
      const mssqlDb: any = {
        dbName: this.mssqlDbName.trim(),
        schema: this.mssqlSchema.trim() || 'dbo',
        table: this.mssqlTable.trim(),
        credentialsSecret: this.mssqlCredentialsSecret.trim(),
        useSqlServer: true,
        truncateBeforeWrite: this.dbTruncateBeforeWrite
      };
      const mssqlKeys = this.mssqlKeyFields.filter(k => k && k.trim());
      if (mssqlKeys.length > 0) mssqlDb.keyFields = mssqlKeys;
      config.destination.database = mssqlDb;
    } else if (this.destType === 'scratch') {
      // Nothing is landed: no table, database, key fields or truncate flag.
      // schemaProperties stays — the server requires the sample for the typed header.
      config.destination.scratch = {};
    } else if (this.destType === 'objectstore') {
      const os: any = { prefixKey: this.osPrefix, fileFormat: this.osFormat, deleteBeforeWrite: this.osDeleteBeforeWrite };
      if (this.osBucket.trim()) os.destinationBucketOverride = this.osBucket.trim();
      const partitions = this.osPartitionBy.filter(p => p && p.trim());
      if (partitions.length > 0) os.partitionBy = partitions;
      if (this.osFormat === 'iceberg') {
        os.writeMode = this.osWriteMode || 'append';
        // The server rejects objectStore.keyFields unless writeMode is merge.
        if (os.writeMode === 'merge') {
          const keys = this.osKeyFields.filter(k => k && k.trim());
          if (keys.length > 0) os.keyFields = keys;
        }
      }
      if (this.osProvider === 's3') {
        os.provider = 's3';
        if (this.osEndpoint.trim()) os.endpoint = this.osEndpoint.trim();
        if (this.osCredentialsSecret.trim()) os.credentialsSecret = this.osCredentialsSecret.trim();
      }
      config.destination.objectStore = os;
    } else if (this.destType === 'kafka') {
      config.destination.kafka = { topic: sanitizeIdentifier(this.kafkaTopic) };
    } else if (this.destType === 'activemq') {
      config.destination.activeMQ = { queueName: sanitizeIdentifier(this.amqQueue) };
    } else if (this.destType === 'restendpoint') {
      const re: any = { endpoint: this.restEndpointUrl, async: this.restEndpointAsync, timeoutMs: this.restEndpointTimeout };
      if (this.restEndpointBearerToken) re.bearerToken = this.restEndpointBearerToken;
      if (this.restEndpointApiKey) re.apiKey = this.restEndpointApiKey;
      config.destination.restEndpoint = re;
    } else if (this.destType === 'qdrant') {
      config.destination.qdrant = {
        collectionName: sanitizeIdentifier(this.vectorCollection), embeddingSecretName: this.embeddingSecret,
        qdrantSecretName: this.vectorSecret,
        chunking: { strategy: this.chunkStrategy, chunkSize: this.chunkSize, chunkOverlap: this.chunkOverlap }
      };
    } else if (this.destType === 'weaviate') {
      config.destination.weaviate = {
        className: this.vectorClassName, embeddingSecretName: this.embeddingSecret,
        weaviateSecretName: this.vectorSecret,
        chunking: { strategy: this.chunkStrategy, chunkSize: this.chunkSize, chunkOverlap: this.chunkOverlap }
      };
    } else if (this.destType === 'milvus') {
      config.destination.milvus = {
        collectionName: sanitizeIdentifier(this.vectorCollection), embeddingSecretName: this.embeddingSecret,
        milvusSecretName: this.vectorSecret,
        chunking: { strategy: this.chunkStrategy, chunkSize: this.chunkSize, chunkOverlap: this.chunkOverlap }
      };
    } else if (this.destType === 'chroma') {
      config.destination.chroma = {
        collectionName: sanitizeIdentifier(this.vectorCollection), embeddingSecretName: this.embeddingSecret,
        chromaSecretName: this.vectorSecret,
        chunking: { strategy: this.chunkStrategy, chunkSize: this.chunkSize, chunkOverlap: this.chunkOverlap }
      };
    } else if (this.destType === 'pgvector') {
      config.destination.pgvector = {
        tableName: sanitizeIdentifier(this.vectorTable || this.vectorCollection), schemaName: sanitizeIdentifier(this.vectorSchema),
        embeddingSecretName: this.embeddingSecret, postgresSecretName: this.vectorSecret,
        chunking: { strategy: this.chunkStrategy, chunkSize: this.chunkSize, chunkOverlap: this.chunkOverlap }
      };
    }

    return config;
  }

  create(): void {
    this.error = '';
    this.catalogError = '';
    if (this.restricted && !this.catalog) {
      this.catalogError = this.availableCatalogs.length
        ? 'Choose a catalog: ' + this.availableCatalogs.join(', ')
        : 'No catalog you can edit';
      this.error = this.catalogError;
      return;
    }
    this.creating = true;

    const config: any = this.buildConfig();

    // Set catalog on the pipeline config
    config.catalog = this.catalog || null;

    // Tags + provenance. Emit explicit values (the wizard hydrates both in
    // edit mode, so an empty tags list here is a deliberate clear).
    config.tags = this.tagsInput.split(',').map(t => t.trim()).filter(t => t.length > 0);
    config.provenance = { stamp: this.provenanceStamp };
    // Source of authority: unset means "may be the system of record" (the
    // default); only an explicit derived-copy choice is written as false.
    config.authoritative = this.derivedCopy ? false : null;

    this.pipelineService.createPipeline(config).subscribe({
      next: (body: any) => {
        // The save's `warnings` (a destination left behind, Unity Catalog
        // hints, script notes) travel to the catalog in the navigation state
        // and are shown there once, as a delete's are. Straight to /catalog
        // (the /pipelines redirect lands there too).
        const savedPipeline = this.pipelineName;
        const saveWarnings = deleteWarnings(body).filter(w => w.trim().length > 0);
        const done = () => this.router.navigate(['/catalog'],
          saveWarnings.length > 0 ? { state: { savedPipeline, saveWarnings } } : undefined);
        // If created from a tap, link the tap to this pipeline
        if (this.pipelineSource === 'tap' && this.selectedTapName) {
          const tap = this.taps.find(t => t.name === this.selectedTapName);
          if (tap) {
            tap.targetPipeline = this.pipelineName;
            this.tapService.createOrUpdateTap(tap).subscribe({
              next: () => done(),
              error: () => done()
            });
            return;
          }
        }
        done();
      },
      error: (err: any) => {
        // The server answers a refused save (400; 500 on older servers) with
        // {"error": "<message>"}. Show the message text, not the raw JSON.
        let detail: string;
        const bodyText = httpErrorText({ error: err?.error });
        if (bodyText) {
          detail = bodyText;
        } else if (err.status) {
          detail = 'HTTP ' + err.status + ': ' + (err.statusText || 'Unknown error');
          if (err.error) detail += ' — ' + JSON.stringify(err.error);
        } else {
          detail = err.message || 'Unknown error';
        }
        // A catalog refusal (restricted users) belongs under the catalog field.
        if (isCatalogRefusal(bodyText)) this.catalogError = bodyText;
        this.error = 'Failed to create dataset: ' + detail;
        this.creating = false;
      }
    });
  }
}

package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisException, ObjectStore, PipelineConfig}
import com.google.gson.Gson
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.JavaConverters._

class PipelineValidatorUtilSpec extends AnyFunSuite {

    private val gson = new Gson()

    private def parse(json: String): PipelineConfig = gson.fromJson(json, classOf[PipelineConfig])

    test("missing name is rejected") {
        val e = intercept[DatrisException] { PipelineValidatorUtil.validate(parse("{}")) }
        assert(e.getMessage.contains("'name'"))
    }

    test("name longer than 80 characters is rejected") {
        val longName = "x" * 81
        val e = intercept[DatrisException] {
            PipelineValidatorUtil.validate(parse(s"""{"name":"$longName"}"""))
        }
        assert(e.getMessage.contains("80"))
    }

    test("missing source is rejected") {
        val e = intercept[DatrisException] {
            PipelineValidatorUtil.validate(parse("""{"name":"p"}"""))
        }
        assert(e.getMessage.contains("'source'"))
    }

    test("source without fileAttributes or databaseAttributes is rejected") {
        val e = intercept[DatrisException] {
            PipelineValidatorUtil.validate(parse("""{"name":"p","source":{}}"""))
        }
        assert(e.getMessage.contains("fileAttributes"))
    }

    // --- keyFields schema-membership rule ------------------------------------
    // Non-Mongo engines store columns, so key fields must exist as schema
    // columns. Mongo stores whole `_json` documents and upserts by matching
    // keys INSIDE the document (MongoDBLoader.upsertJSON) — its keys
    // legitimately never appear in the schema and must not be rejected.

    private val keyFieldConfigTemplate =
        """{"name":"p",
          |"source":{"fileAttributes":{},"schemaProperties":{"fields":[{"name":"_json","type":"string"}]}},
          |"destination":{"database":{"dbName":"db","schema":"public","table":"t",%s,"keyFields":["id"]}}}""".stripMargin

    test("postgres destination: keyFields must be schema columns") {
        val cfg = parse(keyFieldConfigTemplate.format(""""usePostgres":true"""))
        val e = intercept[DatrisException] { PipelineValidatorUtil.validate(cfg) }
        assert(e.getMessage.contains("Key field"))
    }

    test("mongo destination: keyFields need not be schema columns (upsert matches inside _json)") {
        val cfg = parse(keyFieldConfigTemplate.format(""""useMongoDB":true"""))
        val thrown =
            try { PipelineValidatorUtil.validate(cfg); None }
            catch { case e: DatrisException => Some(e) }
        // Other unrelated validations may still fire on this minimal config —
        // the exemption only guarantees the keyFields rule itself is skipped.
        assert(!thrown.exists(_.getMessage.contains("Key field")))
    }

    // --- Iceberg format / merge / keyFields rules ----------------------------
    // Every objectStore rule runs BEFORE the existing-pipeline lookup
    // (PipelineConfigIO.read), which needs a live config DB and is unreachable
    // here. Rejection cases therefore assert on the rule's own message. The
    // acceptance case uses a deterministic sentinel that sits AFTER the
    // fileFormat rule and BEFORE the lookup: provider=s3 without
    // destinationBucketOverride. If validate reports the bucket error, the
    // fileFormat rule let "iceberg" through. The in-place parquet→iceberg flip
    // rule lives inside the lookup branch and is covered by the e2e pass.

    private def objectStoreConfig(
        objectStore: String,
        schemaFields: String = """[{"name":"id","type":"string"},{"name":"name","type":"string"}]"""
    ): PipelineConfig =
        parse(
            s"""{"name":"p",
               |"source":{"fileAttributes":{"csvAttributes":{}},"schemaProperties":{"fields":$schemaFields}},
               |"destination":{"objectStore":{"prefixKey":"p",$objectStore}}}""".stripMargin
        )

    private def validationError(cfg: PipelineConfig): Option[String] =
        try { PipelineValidatorUtil.validate(cfg); None }
        catch { case e: DatrisException => Some(e.getMessage) }

    private val s3BucketSentinel = "destinationBucketOverride"

    test("objectStore fileFormat=iceberg is accepted") {
        val cfg = objectStoreConfig(""""fileFormat":"iceberg","provider":"s3"""")
        val err = validationError(cfg)
        assert(err.isDefined && err.get.contains(s3BucketSentinel), s"expected the s3 bucket sentinel, got: $err")
        assert(!err.get.contains("fileFormat"))
    }

    test("objectStore writeMode=merge without keyFields is rejected") {
        val cfg = objectStoreConfig(""""fileFormat":"iceberg","writeMode":"merge"""")
        val err = validationError(cfg)
        assert(err.exists(_.contains("keyFields")), s"expected a keyFields error, got: $err")
    }

    test("objectStore writeMode=merge with fileFormat=parquet is rejected") {
        val cfg = objectStoreConfig(""""fileFormat":"parquet","writeMode":"merge","keyFields":["id"]""")
        val err = validationError(cfg)
        assert(err.exists(m => m.contains("merge") && m.contains("iceberg")), s"expected a merge-requires-iceberg error, got: $err")
    }

    test("objectStore keyFields without writeMode=merge is rejected") {
        val cfg = objectStoreConfig(""""fileFormat":"iceberg","keyFields":["id"]""")
        val err = validationError(cfg)
        assert(err.exists(m => m.contains("keyFields") && m.contains("merge")), s"expected a keyFields-only-for-merge error, got: $err")
    }

    test("objectStore keyFields naming a column not in the destination schema is rejected") {
        val cfg = objectStoreConfig(""""fileFormat":"iceberg","writeMode":"merge","keyFields":["id","nope"]""")
        val err = validationError(cfg)
        assert(err.exists(_.contains("nope")), s"expected an unknown-column error naming 'nope', got: $err")
    }

    test("objectStore writeToTemporaryLocation=true with fileFormat=iceberg is rejected") {
        val cfg = objectStoreConfig(""""fileFormat":"iceberg","writeToTemporaryLocation":true""")
        val err = validationError(cfg)
        assert(err.exists(_.toLowerCase.contains("writetotemporarylocation")), s"expected a writeToTemporaryLocation error, got: $err")
    }

    test("modify lowercases objectStore keyFields like partitionBy") {
        val cfg = objectStoreConfig(""""fileFormat":"iceberg","writeMode":"merge","keyFields":["ID","Name"],"partitionBy":["Name"]""")
        val out = PipelineValidatorUtil.modify(cfg)
        assert(out.destination.objectStore.keyFields.asScala.toList == List("id", "name"))
        assert(out.destination.objectStore.partitionBy.asScala.toList == List("name"))
        assert(out.destination.objectStore.fileFormat == "iceberg")
    }

    // --- existing-pipeline format flip -----------------------------------------
    // The call site sits behind PipelineConfigIO.read, so the rule is exercised
    // directly through the extracted helper.

    private def flipError(existingFormat: String, updatedFormat: String, deleteBeforeWrite: Boolean = false): Option[String] =
        try {
            PipelineValidatorUtil.checkIcebergFormatFlip(
                ObjectStore(prefixKey = "p", fileFormat = existingFormat),
                ObjectStore(prefixKey = "p", fileFormat = updatedFormat, deleteBeforeWrite = deleteBeforeWrite)
            )
            None
        } catch { case e: DatrisException => Some(e.getMessage) }

    test("existing default-format pipeline flipped to iceberg is rejected without deleteBeforeWrite") {
        val err = flipError(null, "iceberg")
        assert(err.exists(m => m.contains("iceberg") && m.contains("deleteBeforeWrite")), s"got: $err")
    }

    test("existing iceberg pipeline flipped to default format is rejected without deleteBeforeWrite") {
        val err = flipError("iceberg", null)
        assert(err.exists(m => m.contains("iceberg") && m.contains("deleteBeforeWrite")), s"got: $err")
    }

    test("iceberg format flip in either direction is accepted with deleteBeforeWrite=true") {
        assert(flipError(null, "iceberg", deleteBeforeWrite = true).isEmpty)
        assert(flipError("iceberg", null, deleteBeforeWrite = true).isEmpty)
        assert(flipError("parquet", "iceberg", deleteBeforeWrite = true).isEmpty)
    }

    test("parquet to orc flip is not subject to the iceberg rule") {
        assert(flipError("parquet", "orc").isEmpty)
        assert(flipError("iceberg", "iceberg").isEmpty)
    }

    test("objectStore writeMode is trimmed before the merge rules apply") {
        val cfg = objectStoreConfig(""""fileFormat":"iceberg","writeMode":" merge """")
        val err = validationError(cfg)
        assert(err.exists(_.contains("keyFields")), s"expected a keyFields error, got: $err")
    }

    test("applyDefaults is a no-op when destination or database is absent") {
        val config = parse("""{"name":"p"}""")
        assert(PipelineValidatorUtil.applyDefaults(config) eq config)
        val noDb = parse("""{"name":"p","destination":{}}""")
        assert(PipelineValidatorUtil.applyDefaults(noDb) eq noDb)
    }

    test("applyDefaults leaves a fully-specified database config unchanged") {
        val config = parse("""{"name":"p","destination":{"database":{"dbName":"mydb","schema":"myschema"}}}""")
        assert(PipelineValidatorUtil.applyDefaults(config) eq config)
    }

    // --- S3 endpoint SSRF guard (story: objectstore-endpoint-ssrf-and-error-bodies, B1) ------
    // The guard is added in the provider=s3 block AFTER the existing https://
    // check, which itself sits AFTER the destinationBucketOverride check. So the
    // bucket sentinel above cannot prove the endpoint rule passed; the
    // deterministic point after the endpoint block is the existing-pipeline
    // lookup. These cases drive validate's stored-config overload with a
    // recording lookup (plans/stories/server-tests-order-dependent.md,
    // Decision 2): acceptance is "validate returned normally and the lookup
    // was reached once", whatever environment an earlier suite left installed;
    // rejection cases assert the SsrfGuard DatrisException text. SsrfGuard
    // honours the `datris.allowPrivateEgress` system property as the runtime
    // equivalent of DATRIS_ALLOW_PRIVATE_EGRESS; it is set and cleared with
    // try/finally so it never leaks into other suites in the forked test JVM.

    private val ssrfMarker = "private, loopback, or link-local"

    private def s3EndpointConfig(provider: String, endpoint: String): PipelineConfig =
        objectStoreConfig(s""""provider":"$provider","destinationBucketOverride":"my-bucket","endpoint":"$endpoint"""")

    /** Runs validate with a stored-config lookup that answers "no stored
      * pipeline" and counts its calls; returns whatever validate threw (None
      * on success) and the number of lookups. */
    private def validationOutcomeAndLookups(cfg: PipelineConfig): (Option[Throwable], Int) = {
        var lookups = 0
        val outcome =
            try { PipelineValidatorUtil.validate(cfg, () => { lookups += 1; null }); None }
            catch { case t: Throwable => Some(t) }
        (outcome, lookups)
    }

    /** Runs validate (no stored pipeline) and returns whatever it throws (None on success). */
    private def validationOutcome(cfg: PipelineConfig): Option[Throwable] = validationOutcomeAndLookups(cfg)._1

    /** The config passed every rule before the existing-pipeline lookup,
      * reached the lookup exactly once, and validated. */
    private def assertValidatesThroughExistingPipelineLookup(cfg: PipelineConfig, label: String): Unit = {
        val (outcome, lookups) = validationOutcomeAndLookups(cfg)
        assert(outcome.isEmpty, s"$label: expected the config to validate, got ${outcome.orNull}")
        assert(lookups == 1, s"$label: expected validate to reach the existing-pipeline lookup once, reached it $lookups times")
    }

    /** The DatrisException message validate threw, or a readable failure when
      * the endpoint was NOT rejected. */
    private def ssrfRejection(cfg: PipelineConfig): String =
        validationOutcome(cfg) match {
            case Some(e: DatrisException) => e.getMessage
            case Some(other) => fail(s"endpoint was not rejected: validate failed with something else ($other)")
            case None => fail("endpoint was not rejected: validate returned normally")
        }

    private def withPrivateEgress[A](enabled: Boolean)(body: => A): A = {
        val key = "datris.allowPrivateEgress"
        val previous = sys.props.get(key)
        if (enabled) sys.props(key) = "true" else sys.props -= key
        try body
        finally previous match {
                case Some(v) => sys.props(key) = v
                case None => sys.props -= key
            }
    }

    test("provider=s3 with a loopback endpoint is rejected with the SsrfGuard message") {
        withPrivateEgress(enabled = false) {
            val err = ssrfRejection(s3EndpointConfig("s3", "https://127.0.0.1/some-bucket"))
            assert(err.contains(ssrfMarker), s"expected the SsrfGuard rejection, got: $err")
            assert(err.contains("127.0.0.1"), s"message must name the resolved address, got: $err")
        }
    }

    test("provider=s3 with a link-local (cloud metadata) endpoint is rejected with the SsrfGuard message") {
        withPrivateEgress(enabled = false) {
            val err = ssrfRejection(s3EndpointConfig("s3", "https://169.254.169.254/latest/meta-data"))
            assert(err.contains(ssrfMarker), s"expected the SsrfGuard rejection, got: $err")
        }
    }

    test("provider=s3 with a loopback endpoint is accepted when datris.allowPrivateEgress=true") {
        withPrivateEgress(enabled = true) {
            assertValidatesThroughExistingPipelineLookup(s3EndpointConfig("s3", "https://127.0.0.1/some-bucket"), "allowPrivateEgress opt-in")
        }
    }

    test("provider=minio is unaffected by the S3 endpoint guard, whatever the endpoint") {
        withPrivateEgress(enabled = false) {
            // Note: provider=minio has no bucket-override requirement either, so
            // the only thing left between the objectStore rules and the lookup
            // is the guard — it must not fire for minio.
            assertValidatesThroughExistingPipelineLookup(
                objectStoreConfig(""""provider":"minio","endpoint":"https://127.0.0.1:9000""""),
                "provider=minio loopback endpoint"
            )
            assertValidatesThroughExistingPipelineLookup(
                objectStoreConfig(""""provider":"minio","endpoint":"http://minio:9000""""),
                "provider=minio http endpoint"
            )
        }
    }

    test("provider=s3 with a normal AWS endpoint still validates") {
        // SsrfGuard resolves the host. Offline this would fail for the wrong
        // reason ("Could not resolve host"), so cancel rather than fail when
        // the machine cannot resolve it.
        val host = "s3.us-east-1.amazonaws.com"
        val resolvable =
            try { java.net.InetAddress.getAllByName(host).nonEmpty }
            catch { case _: Exception => false }
        assume(resolvable, s"$host does not resolve on this machine; cannot exercise the public-endpoint path")
        withPrivateEgress(enabled = false) {
            assertValidatesThroughExistingPipelineLookup(s3EndpointConfig("s3", s"https://$host"), "public AWS endpoint")
        }
    }

    test("provider=s3 https:// check still runs before the guard: http:// loopback is rejected for http, not SSRF") {
        withPrivateEgress(enabled = false) {
            val err = validationError(s3EndpointConfig("s3", "http://127.0.0.1/some-bucket"))
            assert(err.exists(_.contains("https://")), s"expected the existing https:// rule, got: $err")
            assert(!err.exists(_.contains(ssrfMarker)), s"https:// rule must fire first, got: $err")
        }
    }

    // --- MinIO bucket allowlist (story: objectstore-bucket-allowlist, B2) ------
    // Seam pinned: the allowlist is read from the `datris.objectStoreBucketAllowlist`
    // system property (runtime twin of DATRIS_OBJECTSTORE_BUCKET_ALLOWLIST), set
    // and cleared with try/finally like the SSRF cases above. The rule sits in
    // the objectStore block BEFORE the existing-pipeline lookup, so acceptance
    // is again "validated, lookup reached once" and rejection is a
    // DatrisException naming the bucket and the variable. The `<env>-data`
    // implicit allowance is pinned at the seam in ObjectStoreSparkSpec and
    // covered by the e2e pass.

    private val allowlistVariable = "DATRIS_OBJECTSTORE_BUCKET_ALLOWLIST"

    private def withBucketAllowlist[A](value: Option[String])(body: => A): A = {
        val key = "datris.objectStoreBucketAllowlist"
        val previous = sys.props.get(key)
        value match {
            case Some(v) => sys.props(key) = v
            case None => sys.props -= key
        }
        try body
        finally previous match {
                case Some(v) => sys.props(key) = v
                case None => sys.props -= key
            }
    }

    private def minioOverrideConfig(bucket: String): PipelineConfig =
        objectStoreConfig(s""""provider":"minio","destinationBucketOverride":"$bucket"""")

    test("bucket allowlist unset: a provider=minio destinationBucketOverride validates (unchanged behaviour)") {
        withBucketAllowlist(None) {
            assertValidatesThroughExistingPipelineLookup(minioOverrideConfig("shared-bucket"), "allowlist unset, minio override")
        }
    }

    test("bucket allowlist set and the minio override is listed: validates") {
        withBucketAllowlist(Some(" team-a , team-b ,, ")) {
            assertValidatesThroughExistingPipelineLookup(minioOverrideConfig("team-b"), "allowlist set, listed minio override")
        }
    }

    test("bucket allowlist set and the minio override is not listed: rejected naming the bucket and the variable") {
        withBucketAllowlist(Some("team-a,team-b")) {
            val err = validationOutcome(minioOverrideConfig("other-env-data")) match {
                case Some(e: DatrisException) => e.getMessage
                case Some(other) => fail(s"non-listed minio bucket was not rejected: validate failed with something else ($other)")
                case None => fail("non-listed minio bucket was not rejected: validate returned normally")
            }
            assert(err.contains("other-env-data"), s"message must name the bucket, got: $err")
            assert(err.contains(allowlistVariable), s"message must name $allowlistVariable, got: $err")
        }
    }

    test("bucket allowlist set: a provider=s3 destinationBucketOverride validates whether or not it is listed") {
        withBucketAllowlist(Some("team-a")) {
            assertValidatesThroughExistingPipelineLookup(
                objectStoreConfig(""""provider":"s3","destinationBucketOverride":"customer-owned-bucket""""),
                "allowlist set, provider=s3 override not listed"
            )
        }
    }

    // --- scratch destination (story: scratch-destination-server) --------------
    // `destination.scratch: {}` lands the run as a JSON-lines object instead of
    // a database/table. Structured and semi-structured sources only, never in
    // combination with another destination, and the existing
    // `source.schemaProperties` requirement still applies. The rejection cases
    // use database/kafka companions (not objectStore) so they never reach the
    // existing-pipeline lookup regardless of where the scratch block sits.

    private def scratchConfig(source: String, schemaFields: String, extraDestination: String = "", schemaProperties: Boolean = true): PipelineConfig = {
        val schema = if (schemaProperties) s""","schemaProperties":{"fields":[$schemaFields]}""" else ""
        parse(
            s"""{"name":"p",
               |"source":{"fileAttributes":{$source}$schema},
               |"destination":{"scratch":{}$extraDestination}}""".stripMargin
        )
    }

    private val csvSource = """"csvAttributes":{}"""
    private val csvSchema = """{"name":"id","type":"string"},{"name":"name","type":"string"}"""

    test("scratch combined with another destination is rejected") {
        val withDb = scratchConfig(
            csvSource,
            csvSchema,
            extraDestination = ""","database":{"dbName":"datris","schema":"public","table":"t","usePostgres":true}"""
        )
        assert(withDb.destination.scratch != null, "fixture must parse the scratch destination")
        val err = validationError(withDb)
        assert(err.exists(m => m.contains("scratch") && m.toLowerCase.contains("combined")), s"expected the scratch-alone rule, got: $err")

        val withKafka = scratchConfig(csvSource, csvSchema, extraDestination = ""","kafka":{"topic":"events"}""")
        val err2 = validationError(withKafka)
        assert(err2.exists(m => m.contains("scratch") && m.toLowerCase.contains("combined")), s"expected the scratch-alone rule, got: $err2")
        // Story live-read-naming: the message names Live Read and keeps "scratch".
        assert(err.exists(_.contains("Live Read (scratch)")), s"combined-destination message must say Live Read (scratch), got: $err")
        assert(err2.exists(_.contains("Live Read (scratch)")), s"combined-destination message must say Live Read (scratch), got: $err2")
    }

    test("scratch with an unstructured source is rejected") {
        val cfg = scratchConfig(""""unstructuredAttributes":{"fileExtension":"pdf"}""", csvSchema)
        assert(cfg.destination.scratch != null, "fixture must parse the scratch destination")
        val err = validationError(cfg)
        assert(err.exists(_.contains("scratch")), s"unstructured + scratch must be rejected by a message naming scratch, got: $err")
    }

    test("scratch without source.schemaProperties is rejected") {
        val cfg = scratchConfig(csvSource, csvSchema, schemaProperties = false)
        assert(cfg.destination.scratch != null, "fixture must parse the scratch destination")
        assert(cfg.source.schemaProperties == null)
        val err = validationError(cfg)
        assert(err.exists(_.contains("source.schemaProperties")), s"expected the schemaProperties requirement, got: $err")
    }

    test("modify preserves destination.scratch") {
        // The REST create path runs modify before persisting; a positional
        // Destination rebuild there once dropped scratch, so the stored config
        // was `"destination":{}` and the run dispatched no loader.
        val cfg = scratchConfig(csvSource, csvSchema)
        val out = PipelineValidatorUtil.modify(cfg)
        assert(out.destination.scratch != null, "modify must carry destination.scratch through")
        assert(out.destination.database == null && out.destination.objectStore == null)
        assert(out.source.schemaProperties.fields.asScala.map(_.name).toList == List("id", "name"))
        assert(new Gson().toJson(out.destination).contains("\"scratch\""), "persisted JSON must keep the scratch key")
    }

    test("modify preserves destination.authoritative") {
        val cfg = parse(
            """{"name":"p",
              |"source":{"fileAttributes":{"csvAttributes":{}},"schemaProperties":{"fields":[{"name":"id","type":"string"}]}},
              |"destination":{"authoritative":"postgres",
              |"database":{"dbName":"datris","schema":"public","table":"t","usePostgres":true},
              |"kafka":{"topic":"events"}}}""".stripMargin
        )
        val out = PipelineValidatorUtil.modify(cfg)
        assert(out.destination.authoritative == "postgres", "modify must carry destination.authoritative through")
        assert(out.destination.kafka != null && out.destination.database != null)
    }

    test("scratch alone on a CSV/JSON/XML source validates") {
        val csv = scratchConfig(csvSource, csvSchema)
        assert(csv.destination.scratch != null, "fixture must parse the scratch destination")
        assert(validationError(csv).isEmpty, s"CSV + scratch must validate, got: ${validationError(csv)}")

        val json = scratchConfig(""""jsonAttributes":{}""", """{"name":"_json","type":"string"}""")
        assert(validationError(json).isEmpty, s"JSON + scratch must validate, got: ${validationError(json)}")

        val xml = scratchConfig(""""xmlAttributes":{}""", """{"name":"_xml","type":"string"}""")
        assert(validationError(xml).isEmpty, s"XML + scratch must validate, got: ${validationError(xml)}")
    }

    // --- Unity Catalog opt-in (story: unity-catalog-1-metadata-push) ----------
    // `unityCatalog.enabled` is accepted for a Databricks destination and (story
    // unity-catalog-4-iceberg-register) an objectStore Iceberg destination with
    // credentialsSecret + catalog; any other destination (postgres, mongo,
    // snowflake, scratch, vector) is rejected with the Databricks-only message. The database branch of
    // validate never reaches the existing-pipeline lookup, so a Databricks
    // config with credentialsSecret + warehouse validates cleanly offline.
    // The fixture asserts parse the new field so the rule, not Gson dropping
    // an unknown key, is what these cases exercise.

    private val ucDatabricksOnly = "'unityCatalog.enabled' is only supported for a Databricks destination (destination.database.useDatabricks=true)"

    private def ucConfig(database: String, unityCatalog: String = """{"enabled":true}"""): PipelineConfig =
        parse(
            s"""{"name":"p",
               |"source":{"fileAttributes":{"csvAttributes":{}},"schemaProperties":{"fields":[{"name":"id","type":"string"}]}},
               |"destination":{"database":{"dbName":"datris","schema":"default","table":"t",$database}},
               |"unityCatalog":$unityCatalog}""".stripMargin
        )

    private val databricksDb = """"useDatabricks":true,"credentialsSecret":"dbx","warehouse":"abc123""""

    test("unityCatalog.enabled on a non-Databricks destination is rejected with the Databricks-only message") {
        val pg = ucConfig(""""usePostgres":true""")
        assert(pg.unityCatalog != null && pg.unityCatalog.enabled, "fixture must parse unityCatalog.enabled=true")
        val err = validationError(pg)
        assert(err.exists(_.contains(ucDatabricksOnly)), s"postgres + unityCatalog must be rejected with the Databricks-only message, got: $err")

        val sf = ucConfig(""""useSnowflake":true,"credentialsSecret":"sf","warehouse":"WH"""")
        val err2 = validationError(sf)
        assert(err2.exists(_.contains(ucDatabricksOnly)), s"snowflake + unityCatalog must be rejected, got: $err2")

        val scratch = parse(
            """{"name":"p",
              |"source":{"fileAttributes":{"csvAttributes":{}},"schemaProperties":{"fields":[{"name":"id","type":"string"}]}},
              |"destination":{"scratch":{}},
              |"unityCatalog":{"enabled":true}}""".stripMargin
        )
        val err3 = validationError(scratch)
        assert(err3.exists(_.contains(ucDatabricksOnly)), s"scratch + unityCatalog must be rejected, got: $err3")
    }

    test("unityCatalog.enabled on an unstructured (vector) pipeline is rejected with the Databricks-only message") {
        val cfg = parse(
            """{"name":"p",
              |"source":{"fileAttributes":{"unstructuredAttributes":{"fileExtension":"pdf"}}},
              |"destination":{"pgvector":{"tableName":"t"}},
              |"unityCatalog":{"enabled":true}}""".stripMargin
        )
        val err = validationError(cfg)
        assert(err.exists(_.contains(ucDatabricksOnly)), s"unstructured + unityCatalog must be rejected, got: $err")
    }

    test("unityCatalog.enabled on useDatabricks passes") {
        val cfg = ucConfig(databricksDb)
        assert(cfg.unityCatalog != null && cfg.unityCatalog.enabled, "fixture must parse unityCatalog.enabled=true")
        assert(validationError(cfg).isEmpty, s"databricks + unityCatalog must validate, got: ${validationError(cfg)}")
    }

    test("Databricks with credentialsSecret and no warehouse is accepted (resolved from the secret at connection time)") {
        Seq(
            """"useDatabricks":true,"credentialsSecret":"dbx"""",
            """"useDatabricks":true,"credentialsSecret":"dbx","warehouse":""""",
            """"useDatabricks":true,"credentialsSecret":"dbx","warehouse":"  """"
        ).foreach { db =>
            val cfg = ucConfig(db, unityCatalog = """{"enabled":false}""")
            assert(validationError(cfg).isEmpty, s"$db must validate, got: ${validationError(cfg)}")
        }
    }

    test("Databricks without credentialsSecret is still rejected, with or without a warehouse") {
        Seq(""""useDatabricks":true""", """"useDatabricks":true,"warehouse":"abc123"""").foreach { db =>
            val err = validationError(ucConfig(db, unityCatalog = """{"enabled":false}"""))
            assert(err.exists(_.contains("'credentialsSecret' is required")), s"$db must be rejected, got: $err")
        }
    }

    test("unityCatalog.enabled=false on a non-Databricks destination passes") {
        val cfg = ucConfig(""""usePostgres":true""", unityCatalog = """{"enabled":false}""")
        assert(cfg.unityCatalog != null && !cfg.unityCatalog.enabled)
        assert(validationError(cfg).isEmpty, s"enabled=false must not trip the rule, got: ${validationError(cfg)}")
    }

    test("unityCatalog knobs default to true when only enabled is sent (Gson and Jackson)") {
        val g = ucConfig(databricksDb).unityCatalog
        assert(g.enabled && g.commentsOn && g.tagsOn && g.propertiesOn, s"Gson: $g")
        // Spring Boot's @RequestBody mapper: ParameterNamesModule, no
        // DefaultScalaModule, so Scala default arguments are NOT applied.
        val mapper = new com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(new com.fasterxml.jackson.module.paramnames.ParameterNamesModule())
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        val j = mapper.readValue("""{"enabled":true}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(j.enabled && j.commentsOn && j.tagsOn && j.propertiesOn, s"Jackson: $j")
        val off = mapper.readValue("""{"enabled":true,"tags":false}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(off.commentsOn && !off.tagsOn && off.propertiesOn, s"Jackson explicit false: $off")
        // A full PipelineConfig body through the same mapper keeps the knobs on.
        val cfg = mapper.readValue("""{"name":"p","unityCatalog":{"enabled":true}}""", classOf[PipelineConfig])
        assert(cfg.unityCatalog.enabled && cfg.unityCatalog.commentsOn && cfg.unityCatalog.tagsOn && cfg.unityCatalog.propertiesOn, s"$cfg")
    }

    test("absent unityCatalog parses as null") {
        assert(parse("""{"name":"p"}""").unityCatalog == null)
    }

    // Story: Unity Catalog 3: lineage publish (plans/stories/unity-catalog-3-lineage-publish.md), Step 1.
    test("unityCatalog.lineage defaults on under Jackson (ParameterNamesModule) and Gson; lineage:false turns it off") {
        val mapper = new com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(new com.fasterxml.jackson.module.paramnames.ParameterNamesModule())
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        val j = mapper.readValue("""{"enabled":true}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(j.lineage == null && j.lineageOn, s"Jackson absent lineage: $j")
        val off = mapper.readValue("""{"enabled":true,"lineage":false}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(!off.lineageOn && off.commentsOn && off.tagsOn && off.propertiesOn, s"Jackson lineage=false: $off")
        val on = mapper.readValue("""{"enabled":true,"lineage":true}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(on.lineageOn, s"$on")
        val cfg = mapper.readValue("""{"name":"p","unityCatalog":{"enabled":true,"lineage":false}}""", classOf[PipelineConfig])
        assert(cfg.unityCatalog.enabled && !cfg.unityCatalog.lineageOn, s"$cfg")

        val g = ucConfig(databricksDb).unityCatalog
        assert(g.lineageOn, s"Gson absent lineage: $g")
        val gOff = ucConfig(databricksDb, unityCatalog = """{"enabled":true,"lineage":false}""").unityCatalog
        assert(!gOff.lineageOn, s"Gson lineage=false: $gOff")
        assert(new ai.datris.model.UnityCatalogSync().lineageOn, "no-arg constructor leaves lineage on")
        // Round trip keeps the explicit false (config DB write/read).
        assert(!gson.fromJson(gson.toJson(gOff), classOf[ai.datris.model.UnityCatalogSync]).lineageOn)
    }

    // --- Story: Unity Catalog 4: Iceberg register spike ------------------------
    // (plans/stories/unity-catalog-4-iceberg-register.md), Step 2 / Acceptance
    // bullet 3. validateUnityCatalog runs before the structured rules, so an
    // accepted s3 config reaching the s3 bucket sentinel proves the UC rule let
    // it through. MinIO has no deterministic sentinel before the existing-
    // pipeline lookup (needs a config DB), so the MinIO case only asserts that
    // whatever stops validation is not a unityCatalog rule.

    private def ucObjectStore(objectStore: String, unityCatalog: String): PipelineConfig =
        parse(
            s"""{"name":"p",
               |"source":{"fileAttributes":{"csvAttributes":{}},"schemaProperties":{"fields":[{"name":"id","type":"string"}]}},
               |"destination":{"objectStore":{"prefixKey":"p",$objectStore}},
               |"unityCatalog":$unityCatalog}""".stripMargin
        )

    private val ucRegister = """{"enabled":true,"credentialsSecret":"uc_fixture","catalog":"unity","schema":"default"}"""

    private def anyError(cfg: PipelineConfig): Option[String] =
        try { PipelineValidatorUtil.validate(cfg); None }
        catch { case scala.util.control.NonFatal(e) => Some(String.valueOf(e.getMessage)) }

    test("unityCatalog on an objectStore iceberg destination with credentialsSecret and catalog is accepted (s3)") {
        val cfg = ucObjectStore(""""fileFormat":"iceberg","provider":"s3"""", ucRegister)
        assert(
            cfg.unityCatalog.credentialsSecret == "uc_fixture" && cfg.unityCatalog.catalog == "unity",
            s"fixture must parse the new fields: ${cfg.unityCatalog}"
        )
        val err = validationError(cfg)
        assert(err.isDefined && err.get.contains(s3BucketSentinel), s"expected the s3 bucket sentinel (UC rule passed), got: $err")
        assert(!err.get.contains("unityCatalog"), err.get)
        // fileFormat is case-insensitive for this rule.
        val upper = validationError(ucObjectStore(""""fileFormat":"ICEBERG","provider":"s3"""", ucRegister))
        assert(!upper.exists(_.contains("unityCatalog")), s"ICEBERG must pass the UC rule, got: $upper")
    }

    test("unityCatalog on an objectStore iceberg destination with credentialsSecret and catalog is accepted (minio)") {
        val cfg = ucObjectStore(""""fileFormat":"iceberg","provider":"minio"""", ucRegister)
        val err = anyError(cfg)
        assert(!err.exists(_.contains("unityCatalog")), s"minio + iceberg + unityCatalog must pass the UC rule, got: $err")
        val noProvider = anyError(ucObjectStore(""""fileFormat":"iceberg"""", ucRegister))
        assert(!noProvider.exists(_.contains("unityCatalog")), s"default provider (minio) must pass the UC rule, got: $noProvider")
    }

    test("unityCatalog on an objectStore iceberg destination without catalog or credentialsSecret is rejected") {
        val noCatalog = validationError(ucObjectStore(""""fileFormat":"iceberg","provider":"s3"""", """{"enabled":true,"credentialsSecret":"uc_fixture"}"""))
        assert(noCatalog.exists(_.contains("'unityCatalog.catalog'")), s"got: $noCatalog")
        assert(noCatalog.exists(_.contains("required")), s"got: $noCatalog")

        val blankCatalog = validationError(ucObjectStore(""""fileFormat":"iceberg"""", """{"enabled":true,"credentialsSecret":"uc_fixture","catalog":"  "}"""))
        assert(blankCatalog.exists(_.contains("'unityCatalog.catalog'")), s"blank catalog must be rejected, got: $blankCatalog")

        val noSecret = validationError(ucObjectStore(""""fileFormat":"iceberg"""", """{"enabled":true,"catalog":"unity"}"""))
        assert(noSecret.exists(_.contains("'unityCatalog.credentialsSecret'")), s"got: $noSecret")
    }

    test("unityCatalog on a parquet (or orc / default-format) objectStore destination is rejected") {
        Seq(""""fileFormat":"parquet"""", """"fileFormat":"orc"""", """"provider":"minio"""").foreach { os =>
            val err = validationError(ucObjectStore(os, ucRegister))
            assert(err.exists(m => m.contains("'unityCatalog.enabled'") && m.contains("iceberg")), s"$os: got $err")
            assert(!err.exists(_.contains(ucDatabricksOnly)), s"$os must get the object-store message, not the Databricks-only one: $err")
        }
    }

    test("Databricks with unityCatalog is still accepted and ignores the object-store fields") {
        assert(validationError(ucConfig(databricksDb)).isEmpty)
        val withExtras =
            ucConfig(databricksDb, unityCatalog = """{"enabled":true,"catalog":"other","credentialsSecret":"other_secret","schema":"x","register":false}""")
        assert(withExtras.unityCatalog.catalog == "other", s"fixture must parse the new fields: ${withExtras.unityCatalog}")
        assert(validationError(withExtras).isEmpty, s"got: ${validationError(withExtras)}")
        // Without the object-store fields at all.
        val bare = ucConfig(databricksDb, unityCatalog = """{"enabled":true}""")
        assert(bare.unityCatalog.credentialsSecret == null && bare.unityCatalog.catalog == null)
        assert(validationError(bare).isEmpty)
    }

    test("postgres with unityCatalog is still rejected, and the message no longer says object-store Iceberg is planned") {
        val err = validationError(ucConfig(""""usePostgres":true""", unityCatalog = ucRegister))
        assert(err.exists(_.contains(ucDatabricksOnly)), s"got: $err")
        assert(!err.exists(_.contains("planned")), s"got: $err")
    }

    test("unityCatalog register knob defaults on and schema defaults to 'default' under Jackson (ParameterNamesModule) and Gson") {
        val mapper = new com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(new com.fasterxml.jackson.module.paramnames.ParameterNamesModule())
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        val j = mapper.readValue("""{"enabled":true,"credentialsSecret":"uc_fixture","catalog":"unity"}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(j.register == null && j.registerOn, s"Jackson absent register: $j")
        assert(j.credentialsSecret == "uc_fixture" && j.catalog == "unity", s"$j")
        assert(j.schemaOrDefault == "default", s"Jackson absent schema: $j")
        assert(j.commentsOn && j.tagsOn && j.propertiesOn && j.lineageOn, s"$j")
        val off = mapper.readValue("""{"enabled":true,"register":false,"schema":"sales"}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(!off.registerOn && off.schemaOrDefault == "sales", s"Jackson register=false: $off")
        val cfg = mapper.readValue(s"""{"name":"p","unityCatalog":$ucRegister}""", classOf[PipelineConfig])
        assert(cfg.unityCatalog.registerOn && cfg.unityCatalog.catalog == "unity" && cfg.unityCatalog.schemaOrDefault == "default", s"$cfg")

        val g = gson.fromJson("""{"enabled":true,"credentialsSecret":"uc_fixture","catalog":"unity"}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(g.registerOn && g.schemaOrDefault == "default", s"Gson absent register/schema: $g")
        val gOff = gson.fromJson("""{"enabled":true,"register":false}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(!gOff.registerOn, s"Gson register=false: $gOff")
        assert(!gson.fromJson(gson.toJson(gOff), classOf[ai.datris.model.UnityCatalogSync]).registerOn, "round trip keeps register=false")
        val none = new ai.datris.model.UnityCatalogSync()
        assert(none.registerOn && none.schemaOrDefault == "default" && none.catalog == null && none.credentialsSecret == null, s"no-arg: $none")
    }

    // --- Story: Unity Catalog 5: Iceberg via RESTCatalog -----------------------
    // (plans/stories/unity-catalog-5-iceberg-restcatalog.md), Step 2 / Acceptance
    // bullet 4. `unityCatalog.catalogMode` is a nullable String: null ⇒ register
    // (story-4 behaviour), `register` or `rest` case-insensitively, anything
    // else rejected; Databricks rejects any non-null value; `rest` needs the
    // register knob on. Accepted s3 configs reach the s3 bucket sentinel.

    private val ucModeRegister = """"enabled":true,"credentialsSecret":"uc_fixture","catalog":"unity","schema":"default""""
    private def ucMode(mode: String, extra: String = ""): String = s"""{$ucModeRegister,"catalogMode":"$mode"$extra}"""
    private val icebergS3 = """"fileFormat":"iceberg","provider":"s3""""

    private def passesUcRule(cfg: PipelineConfig): Unit = {
        val err = validationError(cfg)
        assert(err.isDefined && err.get.contains(s3BucketSentinel), s"expected the s3 bucket sentinel (UC rule passed), got: $err")
        assert(!err.get.contains("unityCatalog"), err.get)
    }

    test("catalogMode absent (null) on an objectStore iceberg destination is accepted") {
        val cfg = ucObjectStore(icebergS3, ucRegister)
        assert(cfg.unityCatalog.catalogMode == null, s"absent catalogMode must parse as null: ${cfg.unityCatalog}")
        assert(cfg.unityCatalog.catalogModeOrDefault == "register" && !cfg.unityCatalog.restMode, s"${cfg.unityCatalog}")
        passesUcRule(cfg)
    }

    test("catalogMode register on an objectStore iceberg destination is accepted") {
        val cfg = ucObjectStore(icebergS3, ucMode("register"))
        assert(cfg.unityCatalog.catalogMode == "register", s"fixture must parse catalogMode: ${cfg.unityCatalog}")
        passesUcRule(cfg)
        passesUcRule(ucObjectStore(icebergS3, ucMode("Register")))
    }

    test("catalogMode rest with credentialsSecret and catalog is accepted; without them it is rejected") {
        val cfg = ucObjectStore(icebergS3, ucMode("rest"))
        assert(cfg.unityCatalog.restMode, s"${cfg.unityCatalog}")
        passesUcRule(cfg)
        passesUcRule(ucObjectStore(icebergS3, ucMode("REST")))

        val noCatalog = validationError(ucObjectStore(icebergS3, """{"enabled":true,"credentialsSecret":"uc_fixture","catalogMode":"rest"}"""))
        assert(noCatalog.exists(_.contains("'unityCatalog.catalog'")), s"got: $noCatalog")
        val noSecret = validationError(ucObjectStore(icebergS3, """{"enabled":true,"catalog":"unity","catalogMode":"rest"}"""))
        assert(noSecret.exists(_.contains("'unityCatalog.credentialsSecret'")), s"got: $noSecret")
    }

    test("catalogMode bogus is rejected with the register-rest-or-managed message") {
        // Unity Catalog 7 adds the third value to the message.
        val cfg = ucObjectStore(icebergS3, ucMode("bogus"))
        assert(cfg.unityCatalog.catalogMode == "bogus", s"${cfg.unityCatalog}")
        val err = validationError(cfg)
        assert(err.exists(_.contains("'unityCatalog.catalogMode' must be 'register', 'rest' or 'managed'")), s"got: $err")
    }

    test("catalogMode rest with register:false is rejected") {
        val err = validationError(ucObjectStore(icebergS3, ucMode("rest", extra = ""","register":false""")))
        assert(err.exists(_.contains("'unityCatalog.catalogMode: rest' requires the register knob on")), s"got: $err")
        // register:false without rest is still fine (story 4).
        passesUcRule(ucObjectStore(icebergS3, s"""{$ucModeRegister,"register":false}"""))
    }

    test("Databricks destination with any catalogMode is rejected") {
        Seq("rest", "register", "REST").foreach { mode =>
            val cfg = ucConfig(databricksDb, unityCatalog = s"""{"enabled":true,"catalogMode":"$mode"}""")
            assert(cfg.unityCatalog.catalogMode == mode, s"${cfg.unityCatalog}")
            val err = validationError(cfg)
            assert(err.exists(_.contains("'unityCatalog.catalogMode' applies to object-store Iceberg destinations only")), s"$mode: got $err")
        }
        // An invalid value on Databricks is rejected by either rule.
        val bogus = validationError(ucConfig(databricksDb, unityCatalog = """{"enabled":true,"catalogMode":"bogus"}"""))
        assert(bogus.exists(m => m.contains("'unityCatalog.catalogMode'")), s"bogus: got $bogus")
        // Without catalogMode Databricks still validates.
        assert(validationError(ucConfig(databricksDb)).isEmpty)
    }

    test("catalogMode defaults to register under Jackson (ParameterNamesModule) and Gson; REST reads as rest") {
        val mapper = new com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(new com.fasterxml.jackson.module.paramnames.ParameterNamesModule())
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        val j = mapper.readValue("""{"enabled":true,"credentialsSecret":"uc_fixture","catalog":"unity"}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(j.catalogMode == null && j.catalogModeOrDefault == "register" && !j.restMode, s"Jackson absent catalogMode: $j")
        assert(j.registerOn && j.catalog == "unity", s"$j")
        val jr = mapper.readValue("""{"enabled":true,"catalogMode":"REST"}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(jr.catalogModeOrDefault == "rest" && jr.restMode, s"Jackson REST: $jr")
        val js = mapper.readValue("""{"enabled":true,"catalogMode":"  Register "}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(js.catalogModeOrDefault == "register" && !js.restMode, s"Jackson padded Register: $js")
        val blank = mapper.readValue("""{"enabled":true,"catalogMode":"  "}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(blank.catalogModeOrDefault == "register", s"blank catalogMode: $blank")
        val cfg = mapper.readValue(s"""{"name":"p","unityCatalog":${ucMode("rest")}}""", classOf[PipelineConfig])
        assert(cfg.unityCatalog.restMode && cfg.unityCatalog.registerOn && cfg.unityCatalog.catalog == "unity", s"$cfg")

        val g = gson.fromJson("""{"enabled":true,"credentialsSecret":"uc_fixture","catalog":"unity"}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(g.catalogMode == null && g.catalogModeOrDefault == "register" && !g.restMode, s"Gson absent catalogMode: $g")
        val gr = gson.fromJson("""{"enabled":true,"catalogMode":"REST"}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(gr.restMode, s"Gson REST: $gr")
        assert(gson.fromJson(gson.toJson(gr), classOf[ai.datris.model.UnityCatalogSync]).restMode, "round trip keeps catalogMode")
        val none = new ai.datris.model.UnityCatalogSync()
        assert(none.catalogMode == null && none.catalogModeOrDefault == "register" && !none.restMode && none.registerOn, s"no-arg: $none")
    }

    // --- Story: Unity Catalog 7: Databricks-managed Iceberg mode ---------------
    // (plans/stories/unity-catalog-7-managed-iceberg.md), Step 1 / Acceptance
    // bullet 1. `managed` is a third value of the nullable catalogMode String
    // (`managedMode`, and `throughCatalog` = rest or managed). Any provider is
    // accepted at save time (the provider rule needs the secret, so it is a
    // run-time refusal); the register knob must stay on; deleteBeforeWrite,
    // Databricks destinations and non-Iceberg formats are rejected.

    test("catalogMode managed on an s3 iceberg destination is accepted") {
        val cfg = ucObjectStore(icebergS3, ucMode("managed"))
        assert(cfg.unityCatalog.catalogMode == "managed", s"${cfg.unityCatalog}")
        assert(cfg.unityCatalog.managedMode && cfg.unityCatalog.throughCatalog && !cfg.unityCatalog.restMode, s"${cfg.unityCatalog}")
        passesUcRule(cfg)
        passesUcRule(ucObjectStore(icebergS3, ucMode("MANAGED")))
        // rest is still through the catalog, register is not.
        val rest = ucObjectStore(icebergS3, ucMode("rest")).unityCatalog
        assert(rest.throughCatalog && !rest.managedMode, s"$rest")
        val register = ucObjectStore(icebergS3, ucRegister).unityCatalog
        assert(!register.throughCatalog && !register.managedMode, s"$register")
    }

    test("catalogMode managed on a minio iceberg destination is accepted (provider is a run-time rule)") {
        val err = anyError(ucObjectStore(""""fileFormat":"iceberg","provider":"minio"""", ucMode("managed")))
        assert(!err.exists(m => m.contains("unityCatalog") || m.contains("catalogMode")), s"minio + managed must pass the UC rule, got: $err")
        val noProvider = anyError(ucObjectStore(""""fileFormat":"iceberg"""", ucMode("managed")))
        assert(!noProvider.exists(m => m.contains("unityCatalog") || m.contains("catalogMode")), s"default provider must pass the UC rule, got: $noProvider")
    }

    test("managed is rejected with deleteBeforeWrite, with register:false, on a Databricks destination, and on parquet") {
        val withDelete = validationError(ucObjectStore(icebergS3 + ""","deleteBeforeWrite":true""", ucMode("managed")))
        assert(
            withDelete.exists(_.contains("'deleteBeforeWrite' cannot be combined with catalogMode 'managed': the catalog owns the table's files")),
            s"got: $withDelete"
        )
        // deleteBeforeWrite with rest is not a validation error (the run-time guard handles a committed table).
        passesUcRule(ucObjectStore(icebergS3 + ""","deleteBeforeWrite":true""", ucMode("rest")))

        val registerOff = validationError(ucObjectStore(icebergS3, ucMode("managed", extra = ""","register":false""")))
        assert(registerOff.exists(m => m.contains("requires the register knob on") && m.contains("managed")), s"got: $registerOff")

        val dbx = ucConfig(databricksDb, unityCatalog = """{"enabled":true,"catalogMode":"managed"}""")
        val dbxErr = validationError(dbx)
        assert(dbxErr.exists(_.contains("'unityCatalog.catalogMode' applies to object-store Iceberg destinations only")), s"got: $dbxErr")

        val parquet = validationError(ucObjectStore(""""fileFormat":"parquet","provider":"s3"""", ucMode("managed")))
        assert(parquet.exists(m => m.contains("'unityCatalog.enabled'") && m.contains("iceberg")), s"got: $parquet")
    }

    test("catalogMode managed parses under Jackson (ParameterNamesModule) and Gson and round-trips") {
        val mapper = new com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(new com.fasterxml.jackson.module.paramnames.ParameterNamesModule())
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        val j = mapper.readValue("""{"enabled":true,"catalogMode":" Managed "}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(j.managedMode && j.throughCatalog && !j.restMode && j.catalogModeOrDefault == "managed", s"$j")
        val g = gson.fromJson("""{"enabled":true,"catalogMode":"managed"}""", classOf[ai.datris.model.UnityCatalogSync])
        assert(g.managedMode && g.throughCatalog, s"$g")
        assert(gson.fromJson(gson.toJson(g), classOf[ai.datris.model.UnityCatalogSync]).managedMode, "round trip keeps managed")
        val none = new ai.datris.model.UnityCatalogSync()
        assert(!none.managedMode && !none.throughCatalog, s"no-arg: $none")
    }

    // --- Field protection (story: field-protection-1-stage) ------------------
    // Configs are parsed with Gson, which drops an unknown `protect` key today;
    // `parsesProtect` proves the fixture carries the policy so the rule, not
    // Gson ignoring the key, is what each case exercises. A postgres
    // destination validates offline (no existing-pipeline lookup).

    private def protectConfig(
        sourceFields: String,
        destFields: String = null,
        fileAttributes: String = """"csvAttributes":{"header":true}""",
        database: String = """"usePostgres":true""",
        keyFields: String = null
    ): PipelineConfig = {
        val destSchema = if (destFields == null) "" else s""","schemaProperties":{"fields":$destFields}"""
        val keys = if (keyFields == null) "" else s""","keyFields":$keyFields"""
        parse(
            s"""{"name":"fp",
               |"source":{"fileAttributes":{$fileAttributes},"schemaProperties":{"fields":$sourceFields}},
               |"destination":{"database":{"dbName":"datris","schema":"public","table":"fp",$database$keys}$destSchema}}""".stripMargin
        )
    }

    private def parsesProtect(cfg: PipelineConfig): Unit =
        assert(gson.toJson(cfg.source.schemaProperties).contains("\"protect\""), "fixture must parse SchemaField.protect")

    test("unknown protect method is rejected") {
        val cfg = protectConfig("""[{"name":"mrn","type":"string","protect":{"method":"scramble"}}]""")
        parsesProtect(cfg)
        val err = validationError(cfg)
        assert(err.contains("Field 'mrn': unknown protect.method 'scramble' (hmac, mask, redact, drop, encrypt)"), s"got: $err")
    }

    // Story 5 (field-protection-5-encrypt-reveal): encrypt is accepted; fpe and tokenize stay reserved.
    test("fpe and tokenize are still rejected as not yet supported") {
        Seq("fpe", "tokenize").foreach { m =>
            val cfg = protectConfig(s"""[{"name":"mrn","type":"string","protect":{"method":"$m"}}]""")
            parsesProtect(cfg)
            val err = validationError(cfg)
            assert(err.exists(e => e.contains("'mrn'") && e.contains(s"'$m' is not yet supported")), s"$m: got $err")
        }
    }

    test("preserve on hmac is rejected") {
        val cfg = protectConfig("""[{"name":"mrn","type":"string","protect":{"method":"hmac","preserve":"last4"}}]""")
        parsesProtect(cfg)
        val err = validationError(cfg)
        assert(err.exists(e => e.contains("mrn") && e.contains("preserve")), s"got: $err")
        // preserve outside last4/domain/year/first3 is rejected on mask too
        // (story 10 made first3 valid, so the fixture uses an unknown value).
        val bad = protectConfig("""[{"name":"phone","type":"string","protect":{"method":"mask","preserve":"first5"}}]""")
        val err2 = validationError(bad)
        assert(err2.exists(e => e.contains("phone") && e.contains("preserve")), s"got: $err2")
    }

    test("hmac on an int source field is rejected") {
        val cfg = protectConfig("""[{"name":"mrn","type":"int","protect":{"method":"hmac"}}]""")
        parsesProtect(cfg)
        val err = validationError(cfg)
        assert(err.exists(e => e.contains("mrn") && e.contains("string")), s"got: $err")
    }

    test("hmac on a field whose destination type is int is rejected") {
        val cfg = protectConfig(
            """[{"name":"id","type":"string"},{"name":"mrn","type":"string","protect":{"method":"hmac"}}]""",
            destFields = """[{"name":"id","type":"string"},{"name":"MRN","type":"int"}]"""
        )
        parsesProtect(cfg)
        val err = validationError(cfg)
        assert(err.exists(e => e.toLowerCase.contains("mrn") && e.contains("string")), s"destination matched case-insensitively; got: $err")
    }

    test("drop of a keyFields column is rejected") {
        val cfg = protectConfig(
            """[{"name":"id","type":"string"},{"name":"ssn","type":"string","protect":{"method":"drop"}}]""",
            keyFields = """["ssn"]"""
        )
        parsesProtect(cfg)
        val err = validationError(cfg)
        assert(err.exists(e => e.contains("ssn") && e.toLowerCase.contains("drop") && !e.contains("Key field: ")), s"got: $err")
    }

    test("mask or redact on a keyFields column is rejected; hmac is accepted") {
        Seq("""{"method":"mask","preserve":"last4"}""", """{"method":"redact"}""").foreach { policy =>
            val cfg = protectConfig(
                s"""[{"name":"id","type":"string"},{"name":"Account_No","type":"string","protect":$policy}]""",
                keyFields = """["account_no"]"""
            )
            val err = validationError(cfg)
            assert(err.exists(e => e.contains("Account_No") && e.contains("only hmac keeps rows distinct")), s"$policy got: $err")
        }
        val ok = protectConfig(
            """[{"name":"id","type":"string"},{"name":"account_no","type":"string","protect":{"method":"hmac"}}]""",
            keyFields = """["account_no"]"""
        )
        assert(validationError(ok).isEmpty, s"got: ${validationError(ok)}")
    }

    test("protect on an XML source is rejected") {
        val cfg = parse(
            """{"name":"fp",
              |"source":{"fileAttributes":{"xmlAttributes":{}},"schemaProperties":{"fields":[{"name":"_xml","type":"string","protect":{"method":"redact"}}]}},
              |"destination":{"scratch":{}}}""".stripMargin
        )
        parsesProtect(cfg)
        val err = validationError(cfg)
        assert(err.exists(_.contains("Field protection needs a delimited or JSON source")), s"got: $err")
    }

    test("a valid hmac/mask/redact/drop set passes") {
        val src =
            """[{"name":"id","type":"string"},
              |{"name":"mrn","type":"string","protect":{"method":"hmac"}},
              |{"name":"email","type":"string","protect":{"method":"mask","preserve":"domain"}},
              |{"name":"phone","type":"string","protect":{"method":"mask","preserve":"last4"}},
              |{"name":"dob","type":"string","protect":{"method":"mask","preserve":"year"}},
              |{"name":"code","type":"string","protect":{"method":"mask"}},
              |{"name":"notes","type":"string","protect":{"method":"redact"}},
              |{"name":"age","type":"int","protect":{"method":"drop"}}]""".stripMargin
        val dst =
            """[{"name":"id","type":"string"},{"name":"MRN","type":"string"},{"name":"email","type":"string"},
              |{"name":"phone","type":"string"},{"name":"dob","type":"string"},{"name":"code","type":"string"},
              |{"name":"notes","type":"string"}]""".stripMargin
        val cfg = protectConfig(src, destFields = dst, keyFields = """["id"]""")
        parsesProtect(cfg)
        assert(validationError(cfg).isEmpty, s"got: ${validationError(cfg)}")
        // A JSON source keeps its single `_json` field and names the protected
        // top-level keys beside it (FieldProtection rewrites top-level keys only).
        val json = protectConfig(
            """[{"name":"_json","type":"string"},
              |{"name":"mrn","type":"string","protect":{"method":"hmac"}},
              |{"name":"ssn","type":"string","protect":{"method":"drop"}}]""".stripMargin,
            fileAttributes = """"jsonAttributes":{}"""
        )
        assert(validationError(json).isEmpty, s"JSON source: ${validationError(json)}")
    }

    // --- Field protection 5: encrypt (plans/stories/field-protection-5-encrypt-reveal.md) ---
    // Calls only PipelineValidatorUtil (through `validationError`); encrypt keeps
    // story 1's string-in/string-out rule.

    test("encrypt on a string field passes") {
        val cfg = protectConfig(
            """[{"name":"id","type":"string"},{"name":"email","type":"string","protect":{"method":"encrypt"}}]""",
            destFields = """[{"name":"id","type":"string"},{"name":"email","type":"string"}]""",
            keyFields = """["id"]"""
        )
        parsesProtect(cfg)
        assert(validationError(cfg).isEmpty, s"got: ${validationError(cfg)}")
        val json = protectConfig(
            """[{"name":"_json","type":"string"},{"name":"email","type":"string","protect":{"method":"encrypt"}}]""",
            fileAttributes = """"jsonAttributes":{}"""
        )
        assert(validationError(json).isEmpty, s"JSON source: ${validationError(json)}")
    }

    test("encrypt on an int field is rejected") {
        val src = protectConfig("""[{"name":"ssn","type":"int","protect":{"method":"encrypt"}}]""")
        parsesProtect(src)
        val err = validationError(src)
        assert(err.exists(e => e.contains("'ssn'") && e.contains("'encrypt'") && e.contains("string") && !e.contains("not yet supported")), s"got: $err")
        val dst = protectConfig(
            """[{"name":"id","type":"string"},{"name":"ssn","type":"string","protect":{"method":"encrypt"}}]""",
            destFields = """[{"name":"id","type":"string"},{"name":"ssn","type":"int"}]"""
        )
        val err2 = validationError(dst)
        assert(err2.exists(e => e.contains("ssn") && e.contains("destination field type must be 'string'")), s"got: $err2")
    }

    test("encrypt on a keyFields column is rejected (a fresh IV per value would split one key into many)") {
        val cfg = protectConfig(
            """[{"name":"id","type":"string"},{"name":"account_no","type":"string","protect":{"method":"encrypt"}}]""",
            keyFields = """["account_no"]"""
        )
        val err = validationError(cfg)
        assert(err.exists(e => e.contains("account_no") && e.contains("only hmac keeps rows distinct")), s"got: $err")
    }

    test("a pipeline credentialsSecret naming a server-managed secret is rejected") {
        for (name <- Seq("field-protection", "Field-Protection", "api-keys", "api-key-metadata", "ui-api-key", "oss/field-protection")) {
            val err = validationError(objectStoreConfig(s""""credentialsSecret":"$name""""))
            assert(err.exists(_.contains("is a platform secret and cannot be used as a tap or pipeline secret")), s"[$name] -> $err")
        }
        // An ordinary secret name is unaffected by this rule (later checks may need a live environment).
        val other = scala.util.Try(PipelineValidatorUtil.validate(objectStoreConfig(""""credentialsSecret":"my-s3""""))).failed.toOption
        assert(other.forall(e => !String.valueOf(e.getMessage).contains("platform secret")), other.toString)
    }

    test("secretReferences finds unity catalog, destination and source secret names") {
        val cfg = parse(
            """{"name":"p","unityCatalog":{"credentialsSecret":"uc"},
              |"source":{"databaseAttributes":{"postgresSecretsName":"src-pg"}},
              |"destination":{"database":{"credentialsSecret":"db"},"qdrant":{"embeddingSecretName":"emb","qdrantSecretName":"q"}}}""".stripMargin
        )
        assert(PipelineValidatorUtil.secretReferences(cfg).map(_._2).toSet == Set("uc", "src-pg", "db", "emb", "q"))
        val e = intercept[DatrisException](PipelineValidatorUtil.validate(parse(
            """{"name":"p","source":{"databaseAttributes":{"mysqlSecretsName":"api-keys"}}}"""
        )))
        assert(e.getMessage.contains("'api-keys' is a platform secret"))
    }

    test("a pipeline secret reference that is not a safe secret path is rejected at save") {
        for (name <- Seq("field-protection/.", "field-protection?x=1", "field-protection#a", "my secret")) {
            val err = validationError(objectStoreConfig(s""""credentialsSecret":"$name""""))
            assert(err.contains("Invalid secret name '" + name + "'"), s"[$name] -> $err")
        }
    }

    // --- Field protection 10: HIPAA Safe Harbor preset
    // (plans/stories/field-protection-10-safe-harbor-preset-server.md) ---
    // `protection` gains `preset: String` and `presetExempt: java.util.List[String]`
    // (null = unset). Fixtures parse with Gson; `cfg.protection.preset` is read
    // back so the rule, not Gson dropping an unknown key, is what each case
    // exercises. Class label for a phone column is "phone" (ProtectionPresetSpec).

    private def presetConfig(sourceFields: String, protection: String, fileAttributes: String = """"csvAttributes":{"header":true}"""): PipelineConfig = {
        val cfg = parse(
            s"""{"name":"fp",
               |"source":{"fileAttributes":{$fileAttributes},"schemaProperties":{"fields":$sourceFields}},
               |"destination":{"database":{"dbName":"datris","schema":"public","table":"fp","usePostgres":true}},
               |"protection":$protection}""".stripMargin
        )
        assert(cfg.protection != null && cfg.protection.preset != null, "fixture must parse protection.preset")
        cfg
    }

    private val presetSource =
        """[{"name":"mrn","type":"string","protect":{"method":"hmac"}},
          |{"name":"phone","type":"string"},
          |{"name":"visit_count","type":"int"}]""".stripMargin

    test("an unknown preset is rejected") {
        val cfg = presetConfig("""[{"name":"mrn","type":"string","protect":{"method":"hmac"}}]""", """{"preset":"gdpr-lite"}""")
        val err = validationError(cfg)
        assert(err.exists(e => e.contains("gdpr-lite") && e.contains("hipaa-safe-harbor")), s"must name the bad value and the supported presets; got: $err")
        // Also with no protected field at all (validateFieldProtection must not return early).
        val bare = presetConfig("""[{"name":"visit_count","type":"int"}]""", """{"preset":"gdpr-lite"}""")
        assert(validationError(bare).exists(_.contains("hipaa-safe-harbor")), s"got: ${validationError(bare)}")
    }

    test("a preset pipeline with an unprotected identifier field is rejected naming the field and class") {
        val cfg = presetConfig(presetSource, """{"preset":"hipaa-safe-harbor"}""")
        val err = validationError(cfg)
        assert(
            err.exists(_.contains("Preset 'hipaa-safe-harbor': field 'phone' looks like phone and has no protection")),
            s"got: $err"
        )
        assert(err.exists(_.contains("protection.presetExempt")), s"must say how to exempt it; got: $err")
        // No protected field at all: still enforced.
        val none = presetConfig("""[{"name":"ssn","type":"string"},{"name":"visit_count","type":"int"}]""", """{"preset":"hipaa-safe-harbor"}""")
        assert(validationError(none).exists(_.contains("field 'ssn' looks like ssn")), s"got: ${validationError(none)}")
        // A preset on an XML source is refused like protect is.
        val xml = presetConfig("""[{"name":"_xml","type":"string"}]""", """{"preset":"hipaa-safe-harbor"}""", """"xmlAttributes":{}""")
        assert(validationError(xml).exists(_.contains("Field protection needs a delimited or JSON source")), s"got: ${validationError(xml)}")
    }

    test("presetExempt lets it save") {
        val cfg = presetConfig(presetSource, """{"preset":"hipaa-safe-harbor","presetExempt":["phone"]}""")
        assert(cfg.protection.presetExempt != null && cfg.protection.presetExempt.asScala.toList == List("phone"))
        assert(validationError(cfg).isEmpty, s"got: ${validationError(cfg)}")
    }

    test("a fully protected preset pipeline passes") {
        val src =
            """[{"name":"mrn","type":"string","protect":{"method":"hmac"}},
              |{"name":"patient_name","type":"string","protect":{"method":"redact"}},
              |{"name":"dob","type":"string","protect":{"method":"mask","preserve":"year"}},
              |{"name":"zip","type":"string","protect":{"method":"mask","preserve":"first3"}},
              |{"name":"ssn","type":"string","protect":{"method":"drop"}},
              |{"name":"phone","type":"string","protect":{"method":"redact"}},
              |{"name":"visit_count","type":"int"}]""".stripMargin
        val cfg = presetConfig(src, """{"preset":"hipaa-safe-harbor"}""")
        assert(validationError(cfg).isEmpty, s"got: ${validationError(cfg)}")
        // Absent preset: an unprotected phone saves exactly as before.
        val plain = parse(
            """{"name":"fp",
              |"source":{"fileAttributes":{"csvAttributes":{"header":true}},"schemaProperties":{"fields":[{"name":"phone","type":"string"}]}},
              |"destination":{"database":{"dbName":"datris","schema":"public","table":"fp","usePostgres":true}}}""".stripMargin
        )
        assert(validationError(plain).isEmpty, s"no preset: ${validationError(plain)}")
    }

    test("first3 is accepted only with mask") {
        val ok = protectConfig("""[{"name":"zip","type":"string","protect":{"method":"mask","preserve":"first3"}}]""")
        parsesProtect(ok)
        assert(validationError(ok).isEmpty, s"mask:first3 got: ${validationError(ok)}")
        Seq("hmac", "redact").foreach { m =>
            val bad = protectConfig(s"""[{"name":"zip","type":"string","protect":{"method":"$m","preserve":"first3"}}]""")
            val err = validationError(bad)
            assert(err.exists(e => e.contains("zip") && e.contains("only valid with method 'mask'")), s"$m:first3 got: $err")
        }
        // The unknown-preserve message lists first3 among the allowed values.
        val unknown = protectConfig("""[{"name":"zip","type":"string","protect":{"method":"mask","preserve":"first5"}}]""")
        assert(validationError(unknown).exists(_.contains("first3")), s"got: ${validationError(unknown)}")
    }

    // --- Story 10 review round 1 (JSON, unstructured with no schema, non-string message) ---

    test("a preset on a JSON pipeline is refused: its keys are not visible to the preset") {
        val cfg = presetConfig(
            """[{"name":"_json","type":"string"}]""",
            """{"preset":"hipaa-safe-harbor"}""",
            """"jsonAttributes":{"everyRowContainsObject":true}"""
        )
        assert(
            validationError(cfg).exists(
                _.contains("Preset 'hipaa-safe-harbor' needs a delimited source: a JSON pipeline's keys are not visible to the preset")
            ),
            s"got: ${validationError(cfg)}"
        )
        // protect on a JSON pipeline without a preset is still accepted.
        val plain = protectConfig(
            """[{"name":"_json","type":"string"},{"name":"email","type":"string","protect":{"method":"redact"}}]""",
            fileAttributes = """"jsonAttributes":{"everyRowContainsObject":true}"""
        )
        assert(!validationError(plain).exists(_.contains("Preset")), s"got: ${validationError(plain)}")
    }

    test("a preset on an unstructured pipeline with no source schema is refused") {
        val cfg = parse(
            """{"name":"fp",
              |"source":{"fileAttributes":{"unstructuredAttributes":{"fileExtension":"pdf"}}},
              |"destination":{"objectStore":{"prefixKey":"fp"}},
              |"protection":{"preset":"hipaa-safe-harbor"}}""".stripMargin
        )
        assert(cfg.source.schemaProperties == null && cfg.protection.preset != null)
        assert(validationError(cfg).exists(_.contains("Field protection needs a delimited or JSON source")), s"got: ${validationError(cfg)}")
    }

    test("a recognised non-string field names drop and presetExempt as the ways to pass") {
        val cfg =
            presetConfig("""[{"name":"mrn","type":"string","protect":{"method":"hmac"}},{"name":"dob","type":"date"}]""", """{"preset":"hipaa-safe-harbor"}""")
        val err = validationError(cfg)
        assert(
            err.exists(e => e.contains("field 'dob' looks like date and has no protection") && e.contains("'drop'") && e.contains("protection.presetExempt")),
            s"got: $err"
        )
        assert(!err.exists(_.contains("Add protect to it")), s"got: $err")
        val dropped = presetConfig("""[{"name":"dob","type":"date","protect":{"method":"drop"}}]""", """{"preset":"hipaa-safe-harbor"}""")
        assert(validationError(dropped).isEmpty, s"got: ${validationError(dropped)}")
    }

    // --- Strict evidence mode: provenance.fields (plans/stories/strict-evidence-mode.md) ---
    //
    // Pinned seam (does not exist on main at 3de8be3; the implementation adds it):
    // {{{
    // // ai.datris.model.DatrisEnvironment — from `${provenance.strict:false}` (PROVENANCE_STRICT)
    // provenanceStrict: Boolean = false
    //
    // // ai.datris.util.PipelineValidatorUtil — reads DatrisEnvironment.values.provenanceStrict
    // // (null environment = default mode). Called from validateConfig next to
    // // validateSecretReferences / validateUnityCatalog / validateFieldProtection,
    // // i.e. before the structured/unstructured branch and any config-store lookup.
    // private[util] def validateProvenance(config: PipelineConfig): Unit
    // }}}
    // Under strict, a name in provenance.fields that is not one of
    // ProvenanceStamper.AllFields is refused with a DatrisException naming it.
    // An XML source with provenance.stamp is accepted in both modes.

    private def strictEnv(strict: Boolean): ai.datris.model.DatrisEnvironment = ai.datris.model.DatrisEnvironment(
        initialized = true,
        environment = "test",
        fileNotifierQueue = null,
        ttlFileNotifierQueueMessages = 0,
        pipelineTopic = null,
        pipelineTableName = null,
        archivedMetadataTableName = null,
        pipelineStatusTableName = null,
        fileNotifierMessageTableName = null,
        dataPullTableName = null,
        useApiKeys = false,
        apiKeysSecretName = null,
        postgresSecretName = null,
        mongoDbSecretName = null,
        kafkaProducerSecretName = null,
        kafkaConsumerConfig = null,
        mongoDbConfig = ai.datris.model.MongoDBConfig("mongodb://unused/?serverSelectionTimeoutMS=200&connectTimeoutMS=200", "datris", "datris"),
        minIOConfig = null,
        activeMQConfig = null,
        aiConfig = null,
        aiEnabled = false,
        embeddingSecretName = null,
        qdrantSecretName = null,
        weaviateSecretName = null,
        milvusSecretName = null,
        chromaSecretName = null,
        pgvectorSecretName = null,
        provenanceStrict = strict
    )

    private def withProvenanceStrict[A](strict: Boolean)(body: => A): A =
        ai.datris.testsupport.GlobalStateFixture.around {
            ai.datris.testsupport.GlobalStateFixture.installEnv(strictEnv(strict))
            body
        }

    private def provenanceConfig(fileAttributes: String, fieldsJson: String): PipelineConfig =
        parse(
            s"""{"name":"prov",
               |"source":{"fileAttributes":{$fileAttributes},"schemaProperties":{"fields":[{"name":"id","type":"string"}]}},
               |"destination":{"database":{"dbName":"db","schema":"public","table":"t","usePostgres":true}},
               |"provenance":{"stamp":true$fieldsJson}}""".stripMargin
        )

    private val unknownField = "_datris_bogus"
    private val csvAttrs = """"csvAttributes":{"delimiter":",","header":true}"""
    private val xmlAttrs = """"xmlAttributes":{"everyRowContainsObject":true}"""

    test("strict rejects an unknown provenance field name") {
        val cfg = provenanceConfig(csvAttrs, s""","fields":["_datris_run_id","$unknownField"]""")
        withProvenanceStrict(strict = true) {
            val e = intercept[DatrisException] { PipelineValidatorUtil.validateProvenance(cfg) }
            assert(e.getMessage.contains(unknownField), "the unknown name is named: " + e.getMessage)
            assert(e.getMessage.contains("provenance.fields"), e.getMessage)
            assert(!e.getMessage.contains("'_datris_run_id'"), "a known name is not reported: " + e.getMessage)
            // Reached from validate, before any config-store lookup.
            val viaValidate = validationError(cfg)
            assert(viaValidate.exists(_.contains(unknownField)), s"validate refuses it too, got: $viaValidate")
        }
    }

    test("default accepts an unknown provenance field name") {
        val cfg = provenanceConfig(csvAttrs, s""","fields":["$unknownField"]""")
        withProvenanceStrict(strict = false) {
            PipelineValidatorUtil.validateProvenance(cfg) // must not throw
        }
        ai.datris.testsupport.GlobalStateFixture.around {
            ai.datris.testsupport.GlobalStateFixture.installEnv(null)
            PipelineValidatorUtil.validateProvenance(cfg) // no environment = default mode
        }
    }

    test("strict accepts provenance.stamp on an XML source") {
        withProvenanceStrict(strict = true) {
            PipelineValidatorUtil.validateProvenance(provenanceConfig(xmlAttrs, "")) // must not throw
            PipelineValidatorUtil.validateProvenance(provenanceConfig(xmlAttrs, ""","fields":["_datris_run_id","_datris_source"]"""))
        }
        withProvenanceStrict(strict = false) {
            PipelineValidatorUtil.validateProvenance(provenanceConfig(xmlAttrs, ""))
        }
    }

    // --- SQL Server destination (plans/stories/mssql-destination.md, Acceptance 1) ---
    // `Database.useSqlServer` joins the exactly-one-engine count and requires a
    // credentialsSecret; database destinations have no source-type gate, so a
    // JSON (`_json`) or XML (`_xml`) source with useSqlServer validates like
    // Postgres does. The database branch never reaches the existing-pipeline
    // lookup, so a complete config validates cleanly offline. Today Gson drops
    // the unknown key, so these cases fail on the zero-engines message.

    private def sqlServerConfig(
        database: String,
        fileAttributes: String = """"csvAttributes":{}""",
        fields: String = """[{"name":"id","type":"string"}]"""
    ): PipelineConfig =
        parse(
            s"""{"name":"p",
               |"source":{"fileAttributes":{$fileAttributes},"schemaProperties":{"fields":$fields}},
               |"destination":{"database":{"dbName":"datris","schema":"dbo","table":"t",$database}}}""".stripMargin
        )

    test("useSqlServer without credentialsSecret is rejected with the Platform-tab message") {
        val err = validationError(sqlServerConfig(""""useSqlServer":true"""))
        assert(
            err.exists(m => m.contains("useSqlServer") && m.contains("'credentialsSecret' is required") && m.contains("Configuration → Secrets → Platform")),
            s"expected the useSqlServer credentialsSecret message, got: $err"
        )
    }

    test("useSqlServer with credentialsSecret on a CSV source validates") {
        val cfg = sqlServerConfig(""""useSqlServer":true,"credentialsSecret":"mssql"""")
        assert(validationError(cfg).isEmpty, s"CSV + useSqlServer must validate, got: ${validationError(cfg)}")
    }

    test("useSqlServer plus usePostgres is rejected as multiple are currently set") {
        val err = validationError(sqlServerConfig(""""useSqlServer":true,"usePostgres":true,"credentialsSecret":"mssql""""))
        assert(err.exists(_.contains("multiple are currently set")), s"expected the multiple-engines message, got: $err")
    }

    test("the exactly-one-engine message names useSqlServer") {
        val err = validationError(sqlServerConfig(""""credentialsSecret":"mssql""""))
        assert(err.exists(m => m.contains("exactly one of") && m.contains("useSqlServer")), s"got: $err")
    }

    test("a JSON source (single _json field) with useSqlServer validates") {
        val cfg = sqlServerConfig(
            """"useSqlServer":true,"credentialsSecret":"mssql"""",
            fileAttributes = """"jsonAttributes":{}""",
            fields = """[{"name":"_json","type":"string"}]"""
        )
        assert(validationError(cfg).isEmpty, s"JSON + useSqlServer must validate, got: ${validationError(cfg)}")
    }

    test("an XML source (single _xml field) with useSqlServer validates") {
        val cfg = sqlServerConfig(
            """"useSqlServer":true,"credentialsSecret":"mssql"""",
            fileAttributes = """"xmlAttributes":{}""",
            fields = """[{"name":"_xml","type":"string"}]"""
        )
        assert(validationError(cfg).isEmpty, s"XML + useSqlServer must validate, got: ${validationError(cfg)}")
    }

    test("stored configs without useSqlServer still validate (backward compat)") {
        val pg = sqlServerConfig(""""usePostgres":true""")
        assert(validationError(pg).isEmpty, s"postgres config must still validate, got: ${validationError(pg)}")
        val pgJson = sqlServerConfig(""""usePostgres":true""", fileAttributes = """"jsonAttributes":{}""", fields = """[{"name":"_json","type":"string"}]""")
        assert(validationError(pgJson).isEmpty, s"postgres JSON config must still validate, got: ${validationError(pgJson)}")
    }

    // --- column-type-text-escaping: a null field type on an unstructured save

    test("an unstructured pipeline with a null field type validates and modifies without failing, keeping the null for the type rule") {
        val cfg = parse(
            """{"name":"u","source":{"schemaProperties":{"fields":[{"name":"A"},{"name":"B","type":"STRING"}]},""" +
                """"fileAttributes":{"unstructuredAttributes":{"fileExtension":"pdf"}}},""" +
                """"destination":{"schemaProperties":{"fields":[{"name":"C"}]},"objectStore":{"prefixKey":"docs"}}}"""
        )
        PipelineValidatorUtil.validate(cfg)
        val out = PipelineValidatorUtil.modify(cfg)
        assert(out.source.schemaProperties.fields.asScala.map(f => (f.name, f.`type`)).toList == List(("a", null), ("b", "string")))
        assert(out.destination.schemaProperties.fields.asScala.map(f => (f.name, f.`type`)).toList == List(("c", null)))
        // the save's type rule answers it (400 in PipelineAPIController.columnTypeRefusal)
        val p = ColumnTypeText.changedProblem(out, null)
        assert(p.exists(t => t.contains("Invalid field type passed") && t.contains("'a'")), p.toString)
    }

    // Story: dest-types-apply-with-object-store (Step 1 characterisation): no
    // save rule forbids a database table and an object store on one pipeline.
    test("a pipeline with a postgres table and a parquet object store passes validation") {
        val cfg = parse(
            """{"name":"p",
              |"source":{"fileAttributes":{"csvAttributes":{}},"schemaProperties":{"fields":[{"name":"id","type":"string"},{"name":"name","type":"string"}]}},
              |"destination":{
              |  "database":{"dbName":"db","schema":"public","table":"t","usePostgres":true},
              |  "objectStore":{"prefixKey":"p","fileFormat":"parquet"}}}""".stripMargin
        )
        PipelineValidatorUtil.validate(cfg, () => null)
    }

    // Story: iceberg-partition-spec-is-the-guard (Decision 4). The existing-
    // pipeline partition rules are driven through validate's stored-config
    // overload: the refusal text must name the direction of the change, and
    // an empty partitionBy list is no partitioning.

    private def partitionedConfig(partitionBy: String): PipelineConfig =
        objectStoreConfig(""""fileFormat":"parquet"""" + (if (partitionBy == null) "" else s""","partitionBy":$partitionBy"""))

    private def partitionEditError(stored: String, candidate: String): Option[String] =
        try { PipelineValidatorUtil.validate(partitionedConfig(candidate), () => partitionedConfig(stored)); None }
        catch { case e: DatrisException => Some(e.getMessage) }

    test("removing partitionBy is refused as partitioned to not partitioned, adding it as not partitioned to partitioned") {
        val addsTo = "(?s).*from (no partition|not partitioned|unpartitioned) to partitioned.*"
        val removing = partitionEditError("""["name"]""", null)
        assert(removing.exists(_.contains("from partitioned to not partitioned")), s"removing ([name] -> null): $removing")
        assert(!removing.exists(_.matches(addsTo)), s"removing ([name] -> null) must not read as adding: $removing")
        val adding = partitionEditError(null, """["name"]""")
        assert(adding.exists(_.matches(addsTo)), s"adding (null -> [name]): $adding")
        assert(!adding.exists(_.contains("to not partitioned")), s"adding (null -> [name]) must not read as removing: $adding")
    }

    // Owner ruling (accept and warn; nothing accepted today is refused): on
    // v1.63.0 only null on one side is refused, so a non-empty list to or
    // from [] stays accepted; the save warning says what it does.
    test("a non-empty partitionBy to or from an empty list is still accepted, as on v1.63.0") {
        assert(partitionEditError("""["name"]""", "[]").isEmpty, "[name] -> []")
        assert(partitionEditError("[]", """["name"]""").isEmpty, "[] -> [name]")
    }

    test("null to an empty list is not a change") {
        assert(partitionEditError(null, "[]").isEmpty, "null -> []")
        assert(partitionEditError("[]", null).isEmpty, "[] -> null")
        assert(partitionEditError("[]", "[]").isEmpty, "[] -> []")
        assert(partitionEditError(null, null).isEmpty, "null -> null")
    }

    // --- Neo4j graph destination (plans/stories/neo4j-destination.md, Acceptance 4, Step 7) ---
    // Fixtures parse with Gson, which drops the unknown `graph` key today;
    // `graphConfig` proves the block was parsed, so the rule, not Gson ignoring
    // the key, is what each case exercises.

    private val orderFields = """[{"name":"order_id","type":"int"},{"name":"customer_id","type":"int"},{"name":"amount","type":"double"}]"""
    private val placedBy =
        """{"type":"PLACED_BY","sourceField":"customer_id","targetLabel":"Customer","targetKeyField":"customer_id","direction":"out"}"""

    private def graphBlock(
        secret: String = """"graphdb"""",
        label: String = """"Order"""",
        keyFields: String = """["order_id"]""",
        relationships: String = "[" + placedBy + "]"
    ): String =
        s""""graph":{"credentialsSecret":$secret,"label":$label,"keyFields":$keyFields,"relationships":$relationships}"""

    private def graphConfig(
        graph: String = graphBlock(),
        fields: String = orderFields,
        fileAttributes: String = """"csvAttributes":{}""",
        extraDestination: String = ""
    ): PipelineConfig = {
        val cfg = parse(
            s"""{"name":"p",
               |"source":{"fileAttributes":{$fileAttributes},"schemaProperties":{"fields":$fields}},
               |"destination":{$graph$extraDestination}}""".stripMargin
        )
        assert(gson.toJson(cfg.destination).contains("\"graph\""), "fixture must parse Destination.graph")
        cfg
    }

    /** The refusal of `cfg`, which must be one. */
    private def graphRefusal(cfg: PipelineConfig, clue: String = ""): String =
        validationError(cfg).getOrElse(fail("accepted, expected a refusal: " + clue))

    test("graph: a complete config validates, with and without key fields, relationships and a direction") {
        assert(validationError(graphConfig()).isEmpty, validationError(graphConfig()))
        val append = graphConfig(graphBlock(keyFields = "null", relationships = "null"))
        assert(validationError(append).isEmpty, validationError(append))
        val empties = graphConfig(graphBlock(keyFields = "[]", relationships = "[]"))
        assert(validationError(empties).isEmpty, validationError(empties))
        for (direction <- Seq(""","direction":"in"""", ""","direction":"out"""", "")) {
            val rel = s"""[{"type":"PLACED_BY","sourceField":"customer_id","targetLabel":"Customer","targetKeyField":"customer_id"$direction}]"""
            val cfg = graphConfig(graphBlock(relationships = rel))
            assert(validationError(cfg).isEmpty, s"[$direction] -> ${validationError(cfg)}")
        }
    }

    test("graph: the block parses under Jackson (ParameterNamesModule), the mapper POST /pipeline uses, and validates") {
        val mapper = new com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(new com.fasterxml.jackson.module.paramnames.ParameterNamesModule())
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        val rel = """[{"type":"PLACED_BY","sourceField":"customer_id","targetLabel":"Customer","targetKeyField":"customer_id"}]"""
        val cfg = mapper.readValue(
            s"""{"name":"p","source":{"fileAttributes":{"csvAttributes":{"delimiter":",","header":true}},"schemaProperties":{"fields":$orderFields}},
               |"destination":{${graphBlock(relationships = rel)}}}""".stripMargin,
            classOf[PipelineConfig]
        )
        val json = gson.toJson(cfg.destination)
        for (part <- Seq("\"label\":\"Order\"", "\"credentialsSecret\":\"graphdb\"", "\"type\":\"PLACED_BY\"", "\"targetLabel\":\"Customer\""))
            assert(json.contains(part), json)
        assert(validationError(cfg).isEmpty, validationError(cfg))
    }

    test("graph: credentialsSecret and label are required") {
        for (blank <- Seq("null", "\"\"", "\"  \"")) {
            val secret = graphRefusal(graphConfig(graphBlock(secret = blank)), "credentialsSecret " + blank)
            // A name of spaces is answered by the existing secret-name rule, which runs first.
            assert(secret.contains("credentialsSecret") || secret.contains("Invalid secret name"), secret)
            val label = graphRefusal(graphConfig(graphBlock(label = blank)), "label " + blank)
            assert(label.contains("label"), label)
        }
    }

    test("graph: label, relationship type, targetLabel and targetKeyField must be plain identifiers; the refusal names the field") {
        def rel(field: String, value: String): String =
            "[" + parseObject(placedBy, field, value) + "]"
        def parseObject(json: String, field: String, value: String): String = {
            val o = com.google.gson.JsonParser.parseString(json).getAsJsonObject
            o.addProperty(field, value)
            o.toString
        }
        for (bad <- Seq("a`b", "a b", "a-b", "", "x" * 129, "1abc")) {
            val label = graphRefusal(graphConfig(graphBlock(label = new com.google.gson.JsonPrimitive(bad).toString)), "label " + bad)
            assert(label.contains("label"), label)
            for (field <- Seq("type", "targetLabel", "targetKeyField")) {
                val m = graphRefusal(graphConfig(graphBlock(relationships = rel(field, bad))), field + " " + bad)
                assert(m.contains(field), s"$field [$bad] -> $m")
            }
        }
    }

    test("graph: a key field that is not a plain identifier is refused, also one longer than 128 characters that is a column") {
        val quoted = graphRefusal(graphConfig(graphBlock(keyFields = """["order_id","a`b"]""")))
        assert(quoted.toLowerCase.replace(" ", "").contains("keyfield"), quoted)
        // A schema column may be longer than an identifier the statement text accepts.
        val long = "x" * 129
        val cfg = graphConfig(
            graphBlock(keyFields = s"""["$long"]""", relationships = "null"),
            fields = s"""[{"name":"$long","type":"int"}]"""
        )
        val m = graphRefusal(cfg, "129-character key field")
        assert(m.toLowerCase.replace(" ", "").contains("keyfield"), m)
    }

    test("graph: keyFields and sourceField must be destination schema columns") {
        val key = graphRefusal(graphConfig(graphBlock(keyFields = """["order_id","nope_key"]""")))
        assert(key.contains("nope_key"), key)
        val rel = """[{"type":"PLACED_BY","sourceField":"nope_ref","targetLabel":"Customer","targetKeyField":"customer_id"}]"""
        val source = graphRefusal(graphConfig(graphBlock(relationships = rel)))
        assert(source.contains("nope_ref"), source)
        val missing = """[{"type":"PLACED_BY","targetLabel":"Customer","targetKeyField":"customer_id"}]"""
        graphRefusal(graphConfig(graphBlock(relationships = missing)), "no sourceField")
        // The destination schema decides when there is one: a column only the source has is not loaded.
        val narrowed = graphConfig(extraDestination = ""","schemaProperties":{"fields":[{"name":"order_id","type":"int"}]}""")
        assert(graphRefusal(narrowed).contains("customer_id"))
    }

    // The save lower-cases every schema column (`modify`); a key or source field
    // left in the caller's case would name no stored column at run time.
    test("graph: after the save's lower-casing, keyFields and sourceField still name schema columns") {
        val cfg = graphConfig(
            graphBlock(
                keyFields = """["Order_ID"]""",
                relationships = """[{"type":"PLACED_BY","sourceField":"Customer_ID","targetLabel":"Customer","targetKeyField":"customer_id"}]"""
            ),
            fields = """[{"name":"Order_ID","type":"int"},{"name":"Customer_ID","type":"int"}]"""
        )
        assert(validationError(cfg).isEmpty, validationError(cfg))
        val out = PipelineValidatorUtil.modify(cfg)
        val columns = out.source.schemaProperties.fields.asScala.map(_.name).toSet
        val g = gson.toJsonTree(out.destination).getAsJsonObject.getAsJsonObject("graph")
        val named = g.getAsJsonArray("keyFields").asScala.map(_.getAsString).toList :+
            g.getAsJsonArray("relationships").get(0).getAsJsonObject.get("sourceField").getAsString
        named.foreach(n => assert(columns.contains(n), s"'$n' is not one of $columns"))
        assert(g.get("label").getAsString == "Order", "a label keeps its case")
    }

    test("graph: relationships require keyFields") {
        for (none <- Seq("null", "[]")) {
            val m = graphRefusal(graphConfig(graphBlock(keyFields = none)), "keyFields " + none)
            assert(m.contains("keyFields") && m.toLowerCase.contains("relationship"), m)
        }
    }

    test("graph: a relationship direction other than out or in is refused") {
        for (bad <- Seq("both", "outgoing")) {
            val rel = s"""[{"type":"PLACED_BY","sourceField":"customer_id","targetLabel":"Customer","targetKeyField":"customer_id","direction":"$bad"}]"""
            val m = graphRefusal(graphConfig(graphBlock(relationships = rel)), "direction " + bad)
            assert(m.contains("direction"), m)
        }
    }

    test("graph: a JSON or XML document schema is refused with a message saying a graph needs columns") {
        for ((attrs, column) <- Seq(""""jsonAttributes":{}""" -> "_json", """"xmlAttributes":{}""" -> "_xml")) {
            val cfg = graphConfig(
                graphBlock(keyFields = "null", relationships = "null"),
                fields = s"""[{"name":"$column","type":"string"}]""",
                fileAttributes = attrs
            )
            val m = graphRefusal(cfg, column)
            assert(m.toLowerCase.contains("graph") && m.toLowerCase.contains("column"), m)
        }
    }

    test("graph: a column named _datris_pipeline or _datris_pipeline_name is refused as reserved, in any case and either schema") {
        for (name <- Seq("_datris_pipeline", "_datris_pipeline_name", "_DATRIS_PIPELINE", "_Datris_Pipeline_Name")) {
            val columns = s"""[{"name":"order_id","type":"int"},{"name":"$name","type":"string"}]"""
            val g = graphBlock(relationships = "null")
            val inSource = graphRefusal(graphConfig(g, fields = columns), name + " (destination schema taken from the source)")
            assert(inSource.toLowerCase.contains(name.toLowerCase) && inSource.toLowerCase.contains("reserved"), inSource)
            val inDestination = graphRefusal(graphConfig(g, extraDestination = s""","schemaProperties":{"fields":$columns}"""), name + " (destination schema)")
            assert(inDestination.toLowerCase.contains(name.toLowerCase) && inDestination.toLowerCase.contains("reserved"), inDestination)
        }
        // The provenance columns are ordinary columns here.
        val provenance = ProvenanceStamper.AllFields.map(n => s"""{"name":"$n","type":"string"}""").mkString(""",""")
        val ordinary = graphConfig(graphBlock(relationships = "null"), fields = s"""[{"name":"order_id","type":"int"},$provenance]""")
        assert(validationError(ordinary).isEmpty, validationError(ordinary))
    }

    test("graph: refused together with scratch, accepted together with a database") {
        val m = graphRefusal(graphConfig(extraDestination = ""","scratch":{}"""))
        assert(m.contains("scratch") && m.contains("cannot be combined"), m)
        val both = graphConfig(extraDestination = ""","database":{"dbName":"db","schema":"public","table":"t","usePostgres":true}""")
        assert(validationError(both).isEmpty, validationError(both))
    }

    test("graph: refused for an unstructured source, also beside a destination an unstructured source may use") {
        val cfg = graphConfig(
            graphBlock(keyFields = "null", relationships = "null"),
            fields = "[]",
            fileAttributes = """"unstructuredAttributes":{"fileExtension":"pdf"}""",
            extraDestination = ""","qdrant":{"collectionName":"c","embeddingSecretName":"emb","qdrantSecretName":"q"}"""
        )
        val m = graphRefusal(cfg)
        assert(m.toLowerCase.contains("graph") && m.toLowerCase.contains("unstructured"), m)
    }

    test("graph: the secret is among the pipeline's secret references, so a platform secret is refused") {
        assert(PipelineValidatorUtil.secretReferences(graphConfig()).contains("destination.graph.credentialsSecret" -> "graphdb"))
        val m = graphRefusal(graphConfig(graphBlock(secret = """"field-protection"""")))
        assert(m.contains("is a platform secret"), m)
    }

    test("an existing Postgres config still validates: no graph block, the reserved graph names are plain columns there") {
        val cfg = parse(
            """{"name":"p",
              |"source":{"fileAttributes":{"csvAttributes":{}},"schemaProperties":{"fields":[{"name":"id","type":"string"},{"name":"_datris_pipeline","type":"string"}]}},
              |"destination":{"database":{"dbName":"db","schema":"public","table":"t","usePostgres":true,"keyFields":["id"]}}}""".stripMargin
        )
        assert(validationError(cfg).isEmpty, validationError(cfg))
        assert(!gson.toJson(PipelineValidatorUtil.modify(cfg)).contains("\"graph\""), "no graph block appears on a config without one")
    }

    test("graph: a key field named twice, in any case, is refused") {
        val m = graphRefusal(graphConfig(graphBlock(keyFields = """["order_id","ORDER_ID"]""")))
        assert(m.contains("keyFields") && m.contains("more than once"), m)
    }

    test("graph: a protected key field follows the rule of the other destinations: only hmac keeps rows distinct") {
        def fields(method: String) = s"""[{"name":"order_id","type":"string","protect":{"method":"$method"}},{"name":"customer_id","type":"int"}]"""
        val m = graphRefusal(graphConfig(fields = fields("mask")))
        assert(m.contains("order_id") && m.contains("keyFields"), m)
        assert(validationError(graphConfig(fields = fields("hmac"))).isEmpty)
    }
}

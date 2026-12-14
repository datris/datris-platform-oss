package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import com.google.common.base.Throwables
import com.google.gson.{Gson, GsonBuilder}
import ai.datris.model.{DatrisEnvironment, DatrisException, GlobalJobContext, PipelineConfig}
import ai.datris.util.{
    AIUtil,
    APIKeyValidator,
    CatalogOps,
    DatabricksErrorText,
    DatabricksQueryUtil,
    ObjectStoreQueryUtil,
    PostgresQueryUtil,
    PostgresSql,
    PipelineConfigIO,
    MongoDBQueryUtil,
    SecretsRetrieverUtil,
    SnowflakeQueryUtil,
    SqlServerQueryUtil
}
import ai.datris.ledger.{AccessLedgerCall, AccessLedgerRoutes}
import org.slf4j.{Logger, LoggerFactory}
import org.springframework.http.{HttpStatus, MediaType, ResponseEntity}
import org.springframework.web.bind.annotation._

import scala.collection.JavaConverters._

@RestController
@RequestMapping(Array("/api/v1"))
class QueryAPIController {
    private val logger: Logger = LoggerFactory.getLogger(classOf[QueryAPIController])

    @PostMapping(path = Array("/query/postgres"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def queryPostgres(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any]
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /query/postgres called")
            APIKeyValidator.validate(apiKey)

            val sql = Option(body.get("sql")).map(_.toString)
                .getOrElse(throw new ai.datris.model.DatrisException("'sql' parameter is required"))
            val database = Option(body.get("database")).map(_.toString).getOrElse(DatrisEnvironment.current.postgresDatabase)
            val limit = QueryAPIController.parseLimit(body.get("limit"), 100)

            // Access ledger: the tables the caller's SQL reads, resolved after
            // the read returns, off this thread; never the SQL text.
            val results = AccessLedgerCall.readSql(
                AccessLedgerCall.currentRequest,
                sql,
                s =>
                    AccessLedgerCall.forCallerSql(cs =>
                        AccessLedgerRoutes.postgres(s, database, cs, AccessLedgerCall.postgresDatasetEnv(cs), AccessLedgerCall.postgresSearchPathUsers(cs))
                    )
            )(
                AccessLedgerCall.rows[java.util.List[java.util.Map[String, Any]]](_.size())
            )(PostgresQueryUtil.query(sql, database, limit))

            val gson = new GsonBuilder().serializeNulls().create()
            val response = new java.util.LinkedHashMap[String, Any]()
            response.put("results", results)
            response.put("count", results.size())
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: QueryAPIController.InvalidLimitException =>
                logger.warn("queryPostgres: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/query/mongodb"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def queryMongoDB(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any]
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /query/mongodb called")
            APIKeyValidator.validate(apiKey)

            val collection = Option(body.get("collection")).map(_.toString)
                .getOrElse(throw new ai.datris.model.DatrisException("'collection' parameter is required"))
            val filter = Option(body.get("filter"))
                .map(_.asInstanceOf[java.util.Map[String, Any]])
                .getOrElse(new java.util.HashMap[String, Any]())
            val projection = Option(body.get("projection"))
                .map(_.asInstanceOf[java.util.Map[String, Any]])
                .orNull
            val limit = QueryAPIController.parseLimit(body.get("limit"), 20)

            // The request's `database`; MongoDBQueryUtil resolves the database
            // the query runs against (this or the default) and refuses one the route
            // does not read before any client is created.
            val database = Option(body.get("database")).map(_.toString).orNull
            // Access ledger: the collection in the database the query runs
            // against, matched to the pipelines that write it. A database the
            // route refuses is not a read (it is refused before
            // MongoDBQueryUtil reaches the store).
            val results = AccessLedgerCall.read(
                AccessLedgerCall.currentRequest,
                AccessLedgerCall.forConfigs(cs =>
                    AccessLedgerRoutes.mongodb(
                        MongoDBQueryUtil.resolveQueryDatabase(database, DatrisEnvironment.current),
                        collection,
                        cs,
                        ai.datris.util.SharedDatasets.Env("", None)
                    )
                )
            )(
                AccessLedgerCall.rows[java.util.List[String]](_.size())
            )(MongoDBQueryUtil.query(collection, filter, projection, limit, database))

            // Parse each JSON string back into an object for proper nesting
            val gson = new Gson
            val parsedResults = results.asScala.map(jsonStr =>
                gson.fromJson(jsonStr, classOf[java.util.Map[String, Any]])
            ).asJava

            val response = new java.util.LinkedHashMap[String, Any]()
            response.put("results", parsedResults)
            response.put("count", parsedResults.size())
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: QueryAPIController.InvalidLimitException =>
                logger.warn("queryMongoDB: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case _: MongoDBQueryUtil.DatabaseNotAvailableException =>
                logger.warn("queryMongoDB: refused a database or collection that is not available for queries")
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(MongoDBQueryUtil.DatabaseNotAvailableMessage))
            // Only the two bounds answer 400 with their own message; any other
            // DatrisException (a blocked operator included) keeps the 500.
            case e @ (_: MongoDBQueryUtil.QueryTimeLimitException | _: MongoDBQueryUtil.ResultTooLargeException) =>
                logger.warn("queryMongoDB: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/query/objectstore"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def queryObjectStore(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any],
        request: jakarta.servlet.http.HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /query/objectstore called")
            APIKeyValidator.validate(apiKey)

            val pipelineName = Option(body.get("pipeline")).map(_.toString)
                .getOrElse(throw new DatrisException("'pipeline' parameter is required"))
            QueryAPIController.restrictedPipelineRefusal(request, pipelineName).foreach(r => return r)
            if (ai.datris.auth.CapabilityCheck.isRestrictedSession(request))
                QueryAPIController
                    .restrictedObjectStorePathRefusal(
                        request,
                        ai.datris.util.PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, pipelineName)
                    )
                    .foreach(r => return r)
            val limit = QueryAPIController.parseLimit(body.get("limit"), 100)

            // Access ledger: the pipeline's object-store dataset, exact.
            val result = AccessLedgerCall.read(request, AccessLedgerCall.forPipeline(pipelineName)(AccessLedgerRoutes.objectStore(pipelineName, _)))(
                AccessLedgerCall.rows[ObjectStoreQueryUtil.QueryResult](r => if (r == null || r.rows == null) 0 else r.rows.size())
            )(QueryAPIController.restrictedObjectStoreResult(request, ObjectStoreQueryUtil.query(pipelineName, limit)))
            new ResponseEntity[String](QueryAPIController.objectStoreResponseJson(pipelineName, result), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: QueryAPIController.InvalidLimitException =>
                logger.warn("queryObjectStore: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: DatrisException =>
                logger.warn("query/objectstore: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/query/snowflake"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def querySnowflake(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any],
        request: jakarta.servlet.http.HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /query/snowflake called")
            APIKeyValidator.validate(apiKey)

            val pipelineName = Option(body.get("pipeline")).map(_.toString)
                .getOrElse(throw new DatrisException("'pipeline' parameter is required"))
            val sql = Option(body.get("sql")).map(_.toString)
            // A scope-limited key's caller SQL is refused first: no pipeline
            // is read and nothing reaches the warehouse.
            QueryAPIController.keySqlRefusal(request, sql).foreach(r => return r)
            QueryAPIController.restrictedPipelineRefusal(request, pipelineName).foreach(r => return r)
            QueryAPIController.restrictedSqlRefusal(request, sql).foreach(r => return r)
            val limit = QueryAPIController.parseLimit(body.get("limit"), 100)

            // Access ledger: the server-built preview of the pipeline's table
            // is exact; caller SQL is resolved to the tables it reads after
            // the read returns, off this thread, never keeping its text.
            val countRows = AccessLedgerCall.rows[(SnowflakeQueryUtil.SnowflakeQueryResult, java.util.List[java.util.Map[String, Any]])](_._2.size())
            def run(): (SnowflakeQueryUtil.SnowflakeQueryResult, java.util.List[java.util.Map[String, Any]]) = {
                val r = SnowflakeQueryUtil.query(pipelineName, sql, limit)
                (r, QueryAPIController.restrictedRows(request, r.results))
            }
            val (result, rows) = sql.filter(s => QueryAPIController.callerSqlPresent(Some(s))) match {
                case Some(callerSql) =>
                    AccessLedgerCall.readSql(
                        request,
                        callerSql,
                        s => AccessLedgerCall.forPipelineSql(pipelineName)(AccessLedgerRoutes.warehouse("snowflake", pipelineName, Some(s), _)),
                        AccessLedgerCall.pipelineFallback(pipelineName)
                    )(countRows)(run())
                case None =>
                    AccessLedgerCall.read(request, AccessLedgerCall.forPipeline(pipelineName)(AccessLedgerRoutes.warehouse("snowflake", pipelineName, sql, _)))(
                        countRows
                    )(run())
            }

            val gson = new GsonBuilder().serializeNulls().create()
            val response = new java.util.LinkedHashMap[String, Any]()
            response.put("pipeline", pipelineName)
            response.put("sql", result.sql)
            response.put("results", rows)
            response.put("count", rows.size())
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: QueryAPIController.InvalidLimitException =>
                logger.warn("querySnowflake: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: DatrisException =>
                logger.warn("query/snowflake: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: Exception if QueryAPIController.isSqlFailure(e) =>
                // Warehouse driver failures (SQLException) carry the whole
                // server stack in the message: answer with a short message.
                logger.error("query/snowflake: " + Throwables.getStackTraceAsString(e))
                val (status, body) = QueryAPIController.snowflakeQueryError(e)
                ResponseEntity.status(status).body[String](body)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/query/sqlserver"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def querySqlServer(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any],
        request: jakarta.servlet.http.HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /query/sqlserver called")
            APIKeyValidator.validate(apiKey)

            val pipelineName = Option(body.get("pipeline")).map(_.toString)
                .getOrElse(throw new DatrisException("'pipeline' parameter is required"))
            val sql = Option(body.get("sql")).map(_.toString)
            // A scope-limited key's caller SQL is refused first: no pipeline
            // is read and nothing reaches the warehouse.
            QueryAPIController.keySqlRefusal(request, sql).foreach(r => return r)
            QueryAPIController.restrictedPipelineRefusal(request, pipelineName).foreach(r => return r)
            QueryAPIController.restrictedSqlRefusal(request, sql).foreach(r => return r)
            val limit = QueryAPIController.parseLimit(body.get("limit"), 100)

            // Access ledger: the server-built preview of the pipeline's table
            // is exact; caller SQL is resolved to the tables it reads after
            // the read returns, off this thread, never keeping its text.
            val countRows = AccessLedgerCall.rows[(SqlServerQueryUtil.SqlServerQueryResult, java.util.List[java.util.Map[String, Any]])](_._2.size())
            def run(): (SqlServerQueryUtil.SqlServerQueryResult, java.util.List[java.util.Map[String, Any]]) = {
                val r = SqlServerQueryUtil.query(pipelineName, sql, limit)
                (r, QueryAPIController.restrictedRows(request, r.results))
            }
            val (result, rows) = sql.filter(s => QueryAPIController.callerSqlPresent(Some(s))) match {
                case Some(callerSql) =>
                    AccessLedgerCall.readSql(
                        request,
                        callerSql,
                        s => AccessLedgerCall.forPipelineSql(pipelineName)(AccessLedgerRoutes.warehouse("sqlserver", pipelineName, Some(s), _)),
                        AccessLedgerCall.pipelineFallback(pipelineName)
                    )(countRows)(run())
                case None =>
                    AccessLedgerCall.read(request, AccessLedgerCall.forPipeline(pipelineName)(AccessLedgerRoutes.warehouse("sqlserver", pipelineName, sql, _)))(
                        countRows
                    )(run())
            }

            val gson = new GsonBuilder().serializeNulls().create()
            val response = new java.util.LinkedHashMap[String, Any]()
            response.put("pipeline", pipelineName)
            response.put("sql", result.sql)
            response.put("results", rows)
            response.put("count", rows.size())
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: QueryAPIController.InvalidLimitException =>
                logger.warn("querySqlServer: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: DatrisException =>
                logger.warn("query/sqlserver: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: Exception if QueryAPIController.isSqlFailure(e) =>
                logger.error("query/sqlserver: " + Throwables.getStackTraceAsString(e))
                val (status, body) = QueryAPIController.sqlServerQueryError(e)
                ResponseEntity.status(status).body[String](body)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/query/databricks"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def queryDatabricks(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any],
        request: jakarta.servlet.http.HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /query/databricks called")
            APIKeyValidator.validate(apiKey)

            val pipelineName = Option(body.get("pipeline")).map(_.toString)
                .getOrElse(throw new DatrisException("'pipeline' parameter is required"))
            val sql = Option(body.get("sql")).map(_.toString)
            // A scope-limited key's caller SQL is refused first: no pipeline
            // is read and nothing reaches the warehouse.
            QueryAPIController.keySqlRefusal(request, sql).foreach(r => return r)
            QueryAPIController.restrictedPipelineRefusal(request, pipelineName).foreach(r => return r)
            QueryAPIController.restrictedSqlRefusal(request, sql).foreach(r => return r)
            val limit = QueryAPIController.parseLimit(body.get("limit"), 100)

            // Access ledger: the server-built preview of the pipeline's table
            // is exact; caller SQL is resolved to the tables it reads after
            // the read returns, off this thread, never keeping its text.
            val countRows = AccessLedgerCall.rows[(DatabricksQueryUtil.DatabricksQueryResult, java.util.List[java.util.Map[String, Any]])](_._2.size())
            def run(): (DatabricksQueryUtil.DatabricksQueryResult, java.util.List[java.util.Map[String, Any]]) = {
                val r = DatabricksQueryUtil.query(pipelineName, sql, limit)
                (r, QueryAPIController.restrictedRows(request, r.results))
            }
            val (result, rows) = sql.filter(s => QueryAPIController.callerSqlPresent(Some(s))) match {
                case Some(callerSql) =>
                    AccessLedgerCall.readSql(
                        request,
                        callerSql,
                        s => AccessLedgerCall.forPipelineSql(pipelineName)(AccessLedgerRoutes.warehouse("databricks", pipelineName, Some(s), _)),
                        AccessLedgerCall.pipelineFallback(pipelineName)
                    )(countRows)(run())
                case None =>
                    AccessLedgerCall.read(
                        request,
                        AccessLedgerCall.forPipeline(pipelineName)(AccessLedgerRoutes.warehouse("databricks", pipelineName, sql, _))
                    )(
                        countRows
                    )(run())
            }

            val gson = new GsonBuilder().serializeNulls().create()
            val response = new java.util.LinkedHashMap[String, Any]()
            response.put("pipeline", pipelineName)
            response.put("sql", result.sql)
            response.put("results", rows)
            response.put("count", rows.size())
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: QueryAPIController.InvalidLimitException =>
                logger.warn("queryDatabricks: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: DatrisException =>
                logger.warn("query/databricks: " + e.getMessage)
                ResponseEntity.status(HttpStatus.BAD_REQUEST).body[String](QueryAPIController.jsonError(e.getMessage))
            case e: Exception if QueryAPIController.isSqlFailure(e) =>
                // Warehouse driver failures (SQLException) carry the whole
                // server stack in the message: answer with a short message.
                logger.error("query/databricks: " + Throwables.getStackTraceAsString(e))
                val (status, body) = QueryAPIController.databricksQueryError(e)
                ResponseEntity.status(status).body[String](body)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/query/natural"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def queryNatural(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any]
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /query/natural called")
            APIKeyValidator.validate(apiKey)

            val question = Option(body.get("question")).map(_.toString)
                .getOrElse(throw new DatrisException("'question' parameter is required"))
            val table = Option(body.get("table")).map(_.toString)
                .getOrElse(throw new DatrisException("'table' parameter is required"))
            val database = Option(body.get("database")).map(_.toString).getOrElse(DatrisEnvironment.current.postgresDatabase)
            val schema = Option(body.get("schema")).map(_.toString).getOrElse("public")
            val limit = Option(body.get("limit")).map {
                case d: java.lang.Double => d.intValue()
                case i: java.lang.Integer => i.intValue()
                case other => other.toString.toInt
            }.getOrElse(100)

            // Step 1: Get table columns
            val columnsResult = PostgresQueryUtil.queryBound(PostgresSql.ColumnsOfTableSql, Seq(schema, table), database, 200)
            val columnDefs = columnsResult.asScala.map(row =>
                row.get("column_name").toString + " (" + row.get("data_type").toString + ")"
            ).mkString(", ")

            if (columnDefs.isEmpty)
                throw new DatrisException("Table not found: " + schema + "." + table)

            // Step 2: Ask AI to generate SQL
            val systemPrompt = "You are a SQL expert. Generate a PostgreSQL SELECT query to answer the user's question. " +
                "Return ONLY the SQL query, no explanation, no markdown, no code fences. " +
                "Do not use semicolons. Use LIMIT " + limit + " unless the question implies a specific count."

            val userPrompt = "Table: " + schema + "." + table + "\nColumns: " + columnDefs + "\n\nQuestion: " + question

            logger.info("Generating SQL for question: " + question + ", table: " + schema + "." + table)
            val codegenCfg = DatrisEnvironment.aiConfigForCodegen
            val aiResponse = AIUtil.callAIWithSystem(systemPrompt, userPrompt, codegenCfg)
            val sql = AIUtil.extractText(aiResponse, codegenCfg).trim.stripPrefix("```sql").stripPrefix("```").stripSuffix("```").trim.stripSuffix(";")

            logger.info("Generated SQL: " + sql)

            // Step 3: Execute the generated SQL. Access ledger: the tables the
            // AI-written SQL reads (not the named table), resolved after the
            // read returns, off this thread; never the SQL text.
            val results = AccessLedgerCall.readSql(
                AccessLedgerCall.currentRequest,
                sql,
                s =>
                    AccessLedgerCall.forCallerSql(cs =>
                        AccessLedgerRoutes.natural(
                            table,
                            schema,
                            s,
                            database,
                            cs,
                            AccessLedgerCall.postgresDatasetEnv(cs),
                            AccessLedgerCall.postgresSearchPathUsers(cs)
                        )
                    )
            )(
                AccessLedgerCall.rows[java.util.List[java.util.Map[String, Any]]](_.size())
            )(PostgresQueryUtil.query(sql, database, limit))

            val gson = new GsonBuilder().serializeNulls().create()
            val response = new java.util.LinkedHashMap[String, Any]()
            response.put("question", question)
            response.put("sql", sql)
            response.put("results", results)
            response.put("count", results.size())
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/job/kill"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def killJob(
        @RequestHeader(name = "x-api-key", required = false) apiKey: String,
        @RequestBody body: java.util.Map[String, Any],
        request: jakarta.servlet.http.HttpServletRequest
    ): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /job/kill called")
            APIKeyValidator.validate(apiKey)

            val pipelineToken = Option(body.get("pipelineToken")).map(_.toString)
                .getOrElse(throw new ai.datris.model.DatrisException("'pipelineToken' parameter is required"))

            // A run of a pipeline outside the caller's scope answers exactly
            // as an unknown token; nothing is cancelled.
            QueryAPIController
                .killRefusal(request, pipelineToken, n => PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n))
                .foreach { refused =>
                    logger.error("Error: Job not found for pipeline token: " + pipelineToken)
                    return refused
                }

            GlobalJobContext.killJob(pipelineToken)

            val gson = new Gson
            val response = new java.util.LinkedHashMap[String, Any]()
            response.put("status", "cancelled")
            response.put("pipelineToken", pipelineToken)
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }

    @PostMapping(path = Array("/ai/answer"), consumes = Array(MediaType.APPLICATION_JSON_VALUE), produces = Array(MediaType.APPLICATION_JSON_VALUE))
    def aiAnswer(@RequestHeader(name = "x-api-key", required = false) apiKey: String, @RequestBody body: java.util.Map[String, Any]): ResponseEntity[String] = {
        try {
            logger.info("API endpoint POST /ai/answer called")
            APIKeyValidator.validate(apiKey)

            val query = Option(body.get("query")).map(_.toString)
                .getOrElse(throw new ai.datris.model.DatrisException("'query' parameter is required"))
            val context = Option(body.get("context")).map(_.toString)
                .getOrElse(throw new ai.datris.model.DatrisException("'context' parameter is required"))

            val systemPrompt = "You are a knowledgeable assistant. Answer the user's question based on the provided context. " +
                "Be concise and accurate. If the context does not contain enough information to answer, say so."

            val userPrompt = "Context:\n" + context + "\n\nQuestion: " + query

            val aiResponse = AIUtil.callAIWithSystem(systemPrompt, userPrompt)
            val answer = AIUtil.extractText(aiResponse)

            val gson = new Gson
            val response = new java.util.LinkedHashMap[String, Any]()
            response.put("answer", answer)
            // Provenance handles the caller passed through (e.g. find_data
            // results, _datris_* fields from search hits). Echoed verbatim so
            // the answer text and its provenance travel together; never fed to
            // the model.
            Option(body.get("sources")).foreach(response.put("sources", _))
            new ResponseEntity[String](gson.toJson(response), HttpStatus.OK)
        } catch {
            // The key check's own rejection (bad key 401, store outage 503): ApiErrors.classify
            case e: Exception if APIKeyValidator.isKeyRejection(e) => ApiErrors.internal(e)
            case e: Exception =>
                logger.error("Error: " + Throwables.getStackTraceAsString(e))
                ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body[String](QueryAPIController.errorBody(e))
        }
    }
}

object QueryAPIController {

    /** POST /job/kill, before `GlobalJobContext.killJob`
      * (plans/stories/scoped-key-read-routes.md): the token is resolved to
      * its run's pipeline (`readPipeline` gives the stored config; the run's
      * own config when it is gone). A restricted session, or an API key that
      * holds a `pipeline:run` capability or is limited for pipelines, must
      * hold in scope `pipeline:run` (when it holds any `pipeline:run`
      * capability) and `pipeline:read` ([[ai.datris.auth.CallerVisibility.loadDenial]]).
      * Outside it the answer is exactly
      * the unknown-token one (same status and body for a key and a session,
      * so the route is no oracle). None: kill as today (an unknown token
      * included, and every other caller, for whom nothing is looked up). */
    /** The pipeline of the run `pipelineToken` (the token-to-pipeline lookup
      * of [[killRefusal]]), for the agent policy gate: None for a token of no
      * known run. In memory, no store read. */
    def pipelineOfRun(pipelineToken: String): Option[String] =
        if (pipelineToken == null) None
        else
            Option(GlobalJobContext.findJobContext(pipelineToken)).flatMap(job => Option(job.config)).flatMap(c => Option(c.name))

    def killRefusal(
        request: jakarta.servlet.http.HttpServletRequest,
        pipelineToken: String,
        readPipeline: String => PipelineConfig
    ): Option[ResponseEntity[String]] =
        ai.datris.auth.CapabilityCheck.resolvedKey(request).filter(ai.datris.auth.CallerVisibility.loadChecked).flatMap { rk =>
            val job = if (pipelineToken == null) null else GlobalJobContext.findJobContext(pipelineToken)
            if (job == null) None
            else {
                val runConfig = Option(job.config)
                val config = runConfig.flatMap(c => Option(c.name)).flatMap(n => Option(readPipeline(n))).orElse(runConfig).orNull
                val inScope = config != null &&
                    ai.datris.auth.CallerVisibility.loadDenial(rk, CatalogOps.scopeContext(config.catalog, config.createdByKeyLabel)).isEmpty
                if (inScope) None
                else
                    Some(
                        ResponseEntity
                            .status(HttpStatus.INTERNAL_SERVER_ERROR)
                            .body[String](errorBody(new DatrisException("Job not found for pipeline token: " + pipelineToken)))
                    )
            }
        }

    /** Pipeline-bound queries (objectstore, snowflake, sqlserver,
      * databricks) for a limited caller ([[ai.datris.auth.CapabilityCheck.isLimited]];
      * plans/stories/scoped-key-read-routes.md, Part B): the named pipeline
      * must be one it may read ([[PipelineAPIController.mayRead]] on the
      * stored pipeline's catalog and owner). A restricted user's session gets
      * the same 404 as a missing pipeline; a limited API key gets the
      * capability-denied 403 on `pipeline:read` (shared wording), and a key
      * naming a pipeline that is not stored gets the route's own answer.
      * None for everyone else (nothing read) and when allowed. Checked first,
      * so a hidden pipeline never reveals the rules that follow for an
      * allowed one: a caller `sql` is refused ([[restrictedSqlRefusal]], the
      * warehouse routes then run only their server-built preview of the
      * pipeline's table) and the tap stamp columns are dropped from the
      * result ([[restrictedRows]], [[restrictedObjectStoreResult]]). */
    private[api] def restrictedPipelineRefusal(
        request: jakarta.servlet.http.HttpServletRequest,
        pipelineName: String
    ): Option[ResponseEntity[String]] =
        restrictedPipelineRefusal(request, pipelineName, n => ai.datris.util.PipelineConfigIO.read(DatrisEnvironment.current.pipelineTableName, n))

    /** [[restrictedPipelineRefusal]] with the pipeline read given (called
      * only for a limited caller). */
    private[api] def restrictedPipelineRefusal(
        request: jakarta.servlet.http.HttpServletRequest,
        pipelineName: String,
        read: String => PipelineConfig
    ): Option[ResponseEntity[String]] =
        if (!ai.datris.auth.CapabilityCheck.isLimited(request)) None
        else {
            val config = read(pipelineName)
            if (ai.datris.auth.CapabilityCheck.isRestrictedSession(request))
                if (PipelineAPIController.mayRead(request, config)) None else Some(PipelineAPIController.pipelineNotFound(pipelineName))
            else if (config == null) None
            else PipelineAPIController.keyRefusal(request, "pipeline", "read", CatalogOps.scopeContext(config.catalog, config.createdByKeyLabel))
        }

    /** Object-store preview for a restricted user's session: 400
      * `DestinationTargets.UnsafePathRefusal` when the pipeline's stored
      * prefix or bucket is not a plain path (a glob, escape or `..` segment
      * would make the read reach past the prefix; a pipeline saved before the
      * save-time rule could carry one). None for everyone else and for plain
      * paths. */
    private[api] def restrictedObjectStorePathRefusal(
        request: jakarta.servlet.http.HttpServletRequest,
        config: ai.datris.model.PipelineConfig
    ): Option[ResponseEntity[String]] =
        if (!ai.datris.auth.CapabilityCheck.isRestrictedSession(request) || config == null || config.destination == null) None
        else if (!ai.datris.util.DestinationTargets.unsafeObjectStorePath(config.destination.objectStore)) None
        else
            Some(
                ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body[String](ApiErrors.errorBody(ai.datris.util.DestinationTargets.UnsafePathRefusal))
            )

    /** Body text of the 403 a restricted session gets for a caller `sql`. */
    val RestrictedSqlRefusal: String =
        "Custom SQL is not available for this user. Leave `sql` out to preview the pipeline's table."

    /** Whether the warehouse would run `sql` as caller SQL: exactly the test
      * the warehouse utils apply (`sql.map(_.trim).filter(_.nonEmpty)`), so
      * a value is treated as absent only when it would yield the server-built
      * preview. `String.trim` strips only characters up to U+0020, so a
      * non-breaking space is caller SQL, as is the `toString` of any
      * non-string JSON value (the handlers pass `body.get("sql").toString`). */
    private[datris] def callerSqlPresent(sql: Option[String]): Boolean = sql.exists(_.trim.nonEmpty)

    /** Warehouse queries (snowflake, sqlserver, databricks): any caller
      * `sql` ([[callerSqlPresent]]) is refused with 403, since caller SQL can
      * read any table the connection reaches and any column under any alias.
      *   - A restricted user's session: today's `{"error": ...}` body
      *     ([[RestrictedSqlRefusal]]).
      *   - An API key limited to a catalog or to what it created
      *     ([[keySqlRefusal]]): the capability-denied body with the
      *     install-wide message.
      * Blank `sql` counts as absent (the server-built preview). None for
      * everyone else (nothing computed beyond the identity checks). */
    private[api] def restrictedSqlRefusal(
        request: jakarta.servlet.http.HttpServletRequest,
        sql: Option[String]
    ): Option[ResponseEntity[String]] =
        if (ai.datris.auth.CapabilityCheck.isRestrictedSession(request))
            if (!callerSqlPresent(sql)) None
            else Some(ResponseEntity.status(HttpStatus.FORBIDDEN).body[String](jsonError(RestrictedSqlRefusal)))
        else keySqlRefusal(request, sql)

    /** A caller `sql` from an API key limited to a catalog or to what it
      * created ([[ai.datris.auth.CallerVisibility.limited]]; plans/stories/scoped-key-read-routes.md,
      * Part C, lead ruling 6), even when the named pipeline is in scope: the
      * capability-denied 403 (`error`, `errorKind`, `message`) with
      * [[ai.datris.auth.CallerVisibility.InstallWideRequestMessage]], naming
      * nothing from the SQL; the refusal is noted for the audit log under the
      * route's capability. The handlers call it before anything is read, so
      * no pipeline is looked up and nothing reaches the warehouse. None for
      * sessions (see [[restrictedSqlRefusal]]), no identity, every key that is
      * not limited, and a blank `sql`. */
    private[api] def keySqlRefusal(
        request: jakarta.servlet.http.HttpServletRequest,
        sql: Option[String]
    ): Option[ResponseEntity[String]] =
        if (!callerSqlPresent(sql) || ai.datris.auth.CapabilityCheck.isRestrictedSession(request) || !ai.datris.auth.CapabilityCheck.isLimited(request))
            None
        else {
            val required = (Option(ai.datris.auth.RequestPaths.method(request)), Option(ai.datris.auth.RequestPaths.path(request))) match {
                case (Some(m), Some(p)) =>
                    ai.datris.auth.CapabilityRoutes.lookup(m, p) match {
                        case ai.datris.auth.RouteCheck.Require(r, a) => r + ":" + a
                        case any: ai.datris.auth.RouteCheck.RequireAny => any.primary._1 + ":" + any.primary._2
                        case _ => "query"
                    }
                case _ => "query"
            }
            Some(PipelineAPIController.installWideRefusal(request, "this request", required))
        }

    /** Whether a pipeline-bound query result loses its tap stamp columns:
      * the caller is limited for taps
      * ([[ai.datris.auth.CallerVisibility.limitedTaps]]: a restricted
      * session, or an API key that does not read every tap). A key limited
      * for pipelines only reads every tap, so its rows keep the columns
      * (lead ruling 7, plans/stories/scoped-key-read-routes.md, Part B). */
    private def dropsTapStamps(request: jakarta.servlet.http.HttpServletRequest): Boolean =
        ai.datris.auth.CapabilityCheck.isLimitedFor(request, "tap")

    /** Query result rows for a caller limited for taps ([[dropsTapStamps]]):
      * the tap stamp columns dropped from every row, whatever the tap
      * ([[ai.datris.auth.HiddenTapScrub.dropTapStampColumns]]); the row count
      * is unchanged. `rows` itself for everyone else. */
    private[api] def restrictedRows(
        request: jakarta.servlet.http.HttpServletRequest,
        rows: java.util.List[java.util.Map[String, Any]]
    ): java.util.List[java.util.Map[String, Any]] =
        if (!dropsTapStamps(request)) rows
        else ai.datris.auth.HiddenTapScrub.dropTapStampColumns(rows)

    /** An object-store preview for a caller limited for taps
      * ([[dropsTapStamps]]): the tap stamp columns dropped from both
      * `columns` and `rows` (path, format and snapshot kept). `result`
      * itself for everyone else. */
    private[api] def restrictedObjectStoreResult(
        request: jakarta.servlet.http.HttpServletRequest,
        result: ObjectStoreQueryUtil.QueryResult
    ): ObjectStoreQueryUtil.QueryResult =
        if (!dropsTapStamps(request) || result == null) result
        else
            result.copy(
                columns = ai.datris.auth.HiddenTapScrub.dropTapStampNames(result.columns),
                rows = ai.datris.auth.HiddenTapScrub.dropTapStampColumns(result.rows)
            )

    /** A `limit` request field that is not an integer. */
    final class InvalidLimitException(message: String) extends DatrisException(message)

    /** The request's `limit` (JSON number or numeric string) as an Int, or
      *  `default` when absent. Anything else throws
      *  [[InvalidLimitException]], which the handlers answer with 400. */
    private[api] def parseLimit(raw: Any, default: Int): Int = raw match {
        case null => default
        case d: java.lang.Double => d.intValue()
        case i: java.lang.Integer => i.intValue()
        case other =>
            try other.toString.trim.toInt
            catch {
                case _: NumberFormatException =>
                    throw new InvalidLimitException("limit must be an integer (got \"" + other.toString + "\")")
            }
    }

    /** Longest error message any body built by [[jsonError]] or [[errorBody]] carries. */
    private[api] val MaxErrorMessageLength: Int = 2000

    /** How far into a message [[errorCut]] looks for a cut point. A cut past
      * the cap cannot change the capped output, so a bounded head is enough;
      * the margin covers whitespace that is stripped before a cut. */
    private val ErrorCutHead: Int = MaxErrorMessageLength + 512

    private val DriverStacktrace = "Driver stacktrace:"

    private def isNameStart(c: Char): Boolean = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_' || c == '$'
    private def isNameChar(c: Char): Boolean = isNameStart(c) || (c >= '0' && c <= '9')
    private def isSegmentChar(c: Char): Boolean = isNameChar(c) || c == '<' || c == '>' || c == '-'

    /** True when `s` from `i` reads `[ \t]*at <name>(?:[./]<segment>)+\(`, a
      * stack frame (`at org.apache.Foo.bar(`, `at java.base/java.lang.Thread.run(`).
      * One forward pass that stops at the first character that does not
      * fit; it never crosses a newline. */
    private def frameAt(s: String, from: Int): Boolean = {
        val n = s.length
        var i = from
        while (i < n && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i += 1
        if (!s.startsWith("at ", i)) return false
        i += 3
        if (i >= n || !isNameStart(s.charAt(i))) return false
        while (i < n && isNameChar(s.charAt(i))) i += 1
        var segments = 0
        while (i < n && (s.charAt(i) == '.' || s.charAt(i) == '/') && i + 1 < n && isSegmentChar(s.charAt(i + 1))) {
            i += 1
            while (i < n && isSegmentChar(s.charAt(i))) i += 1
            segments += 1
        }
        segments > 0 && i < n && s.charAt(i) == '('
    }

    /** Where `s` is cut: the first "Driver stacktrace:" or the newline (its
      * `\r` when there is one) before the first frame-shaped line, or 0 when
      * the text starts with a frame; -1 when there is none. Only cut points
      * in the first [[ErrorCutHead]] characters are looked for: each position
      * there is checked once against the fixed marker and each line start
      * there gets one [[frameAt]] pass, so the work is linear in the text
      * looked at, with no regex and no recursion. */
    private def errorCut(s: String): Int = {
        val head = math.min(s.length, ErrorCutHead)
        if (frameAt(s, 0)) return 0
        var i = 0
        while (i < head) {
            val c = s.charAt(i)
            if (c == 'D' && s.startsWith(DriverStacktrace, i)) return i
            if (c == '\n' && frameAt(s, i + 1)) return if (i > 0 && s.charAt(i - 1) == '\r') i - 1 else i
            i += 1
        }
        -1
    }

    /** `message` cut at the first stack frame (a line `at pkg.Class.method(`
      * after spaces or tabs) or "Driver stacktrace:", with the whitespace
      * before the cut removed, then capped at [[MaxErrorMessageLength]]
      * characters ending "...". A line of prose that starts with "at " is not
      * a frame. A message with no frame and within the cap is returned
      * unchanged; null stays null; a message that is nothing but a stack
      * trace becomes `ifEmpty`. Linear in the message (see [[errorCut]]). */
    private[api] def trimErrorMessage(message: String, ifEmpty: => String): String =
        if (message == null) null
        else {
            val at = errorCut(message)
            val cut = if (at < 0) message else message.substring(0, at).stripTrailing()
            if (at >= 0 && cut.trim.isEmpty) ifEmpty
            else DatabricksErrorText.cap(cut, MaxErrorMessageLength)
        }

    /** `{"error": "<message>"}` on one line, `message` trimmed by
      * [[trimErrorMessage]] (a message that is only a stack trace becomes
      * "Request failed"). */
    private[api] def jsonError(message: String): String = rawJsonError(trimErrorMessage(message, "Request failed"))

    /** `{"error": "<message>"}` exactly as given: the warehouse helpers,
      * whose message [[DatabricksErrorText]] has already cut and capped. */
    private def rawJsonError(message: String): String = "{\"error\": " + new Gson().toJson(message) + "}"

    /** Status and `{"error": ...}` body for a SQLException failure of
      *  `POST /query/databricks`: the Databricks error class and first
      *  sentence (404 not found, 400 INVALID_PARAMETER_VALUE, 403 permission,
      *  else 502), never the driver's Thrift dump or stack frames. */
    private[api] def databricksQueryError(e: Throwable): (Int, String) = {
        val (status, message) = DatabricksErrorText.translateWarehouseError(e)
        (status, rawJsonError(message))
    }

    /** True when `e` or anything in its cause chain is a JDBC
      *  [[java.sql.SQLException]] — the only failures the warehouse
      *  translators handle; everything else stays a 500. */
    private[api] def isSqlFailure(e: Throwable): Boolean =
        Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(32).exists(_.isInstanceOf[java.sql.SQLException])

    private val SnowflakeQueryErrorRe = """(?i)SQL compilation error|SQL access control error|does not exist""".r

    /** Status and `{"error": ...}` body for a SQLException failure of
      *  `POST /query/snowflake`: the message's text before any stack frame,
      *  lines joined (Snowflake splits "SQL compilation error:" from the
      *  reason), capped at [[DatabricksErrorText.MaxMessageLength]]. 400 for
      *  compilation / access-control / missing-object errors, else 502. */
    private[api] def snowflakeQueryError(e: Throwable): (Int, String) = {
        val text = if (e == null) "" else DatabricksErrorText.fullText(e)
        val joined = DatabricksErrorText.stripStack(text).linesIterator.map(_.trim).filter(_.nonEmpty).mkString(" ")
        val message = if (joined.nonEmpty) DatabricksErrorText.cap(joined)
        else if (e == null) "Snowflake query failed" else e.getClass.getSimpleName
        // Compilation/access/missing-object errors are the caller's to fix (400);
        // anything else (transport, suspended warehouse) is upstream (502).
        val status = if (SnowflakeQueryErrorRe.findFirstIn(text).isDefined) 400 else 502
        (status, rawJsonError(message))
    }

    private val SqlServerQueryErrorRe =
        """(?i)Invalid object name|Invalid column name|Incorrect syntax|permission was denied|Ambiguous column name|could not be bound|Conversion failed""".r

    /** Status and `{"error": ...}` body for a SQLException failure of
      *  `POST /query/sqlserver`: the driver message before any stack frame,
      *  lines joined, capped like the other warehouses. 400 for errors in the
      *  caller's SQL (unknown object/column, syntax, permission, conversion),
      *  else 502 (transport, server-side failure). */
    private[api] def sqlServerQueryError(e: Throwable): (Int, String) = {
        val text = if (e == null) "" else DatabricksErrorText.fullText(e)
        val joined = DatabricksErrorText.stripStack(text).linesIterator.map(_.trim).filter(_.nonEmpty).mkString(" ")
        val message = if (joined.nonEmpty) DatabricksErrorText.cap(joined)
        else if (e == null) "SQL Server query failed" else e.getClass.getSimpleName
        val status = if (SqlServerQueryErrorRe.findFirstIn(text).isDefined) 400 else 502
        (status, rawJsonError(message))
    }

    /** The body every catch-all 500 in this controller and the other
      *  controllers returns: `{"error": "<message>"}` on one line. The caller
      *  logs the full stack trace; the response carries the message only, cut
      *  at the first stack frame or "Driver stacktrace:" (a Spark job
      *  failure's message holds both) and capped at
      *  [[MaxErrorMessageLength]] characters ([[trimErrorMessage]]), since the
      *  MCP server hands it to agents verbatim. Null-safe: an exception with
      *  no message, or whose message is only a stack trace, yields its simple
      *  class name so the value is always a JSON string. Gson does the
      *  escaping (quotes, backslashes, newlines). */
    private[api] def errorBody(e: Throwable): String =
        rawJsonError(Option(trimErrorMessage(e.getMessage, e.getClass.getSimpleName)).getOrElse(e.getClass.getSimpleName))

    /** The JSON body `POST /api/v1/query/objectstore` returns for a successful
      *  read: pipeline, path, format, columns, results, count, snapshotId,
      *  snapshotTimestamp. Serialized with `serializeNulls` so parquet and ORC
      *  results carry an explicit null for both snapshot fields instead of
      *  omitting them. `snapshotId` is emitted as a JSON string of decimal
      *  digits, never a JSON number: Iceberg snapshot ids routinely exceed
      *  2^53 and a browser cannot round-trip them as numbers. */
    private[api] def objectStoreResponseJson(pipeline: String, result: ObjectStoreQueryUtil.QueryResult): String = {
        val gson = new GsonBuilder().serializeNulls().create()
        val response = new java.util.LinkedHashMap[String, Any]()
        response.put("pipeline", pipeline)
        response.put("path", result.path)
        response.put("format", result.format)
        response.put("columns", result.columns)
        response.put("results", result.rows)
        response.put("count", result.rows.size())
        response.put("snapshotId", Option(result.snapshotId).map(_.toString).orNull)
        response.put("snapshotTimestamp", result.snapshotTimestamp)
        // Only after a read that left files out (see QueryResult.skippedFiles):
        // otherwise the body is exactly the eight fields it always had.
        if (result.skippedFiles != null) response.put("skippedFiles", result.skippedFiles)
        gson.toJson(response)
    }
}

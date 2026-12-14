package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{DatrisEnvironment, DatrisException}
import org.slf4j.{Logger, LoggerFactory}

import java.sql.{Connection, DriverManager}
import java.util.Properties
import scala.collection.JavaConverters._

object PGVectorSearchUtil extends VectorSearchUtility {

    override def storeType: String = "pgvector"
    override def containerParam: String = "table"
    override def containerDefault: String = "documents"
    override def tenantSecretName: String = DatrisEnvironment.current.pgvectorSecretName

    override def searchStore(
        query: String,
        container: String,
        embeddingSecretName: String,
        secretName: String,
        topK: Int,
        requestBody: java.util.Map[String, Any]
    ): java.util.List[java.util.Map[String, Any]] = {
        val schema = Option(requestBody.get("schema")).map(_.toString).getOrElse("public")
        search(query, container, embeddingSecretName, secretName, schema, topK)
    }
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    def search(
        query: String,
        table: String,
        embeddingSecretName: String,
        postgresSecretName: String,
        schema: String = "public",
        topK: Int = 5
    ): java.util.List[java.util.Map[String, Any]] = {

        if (query == null || query.trim.isEmpty)
            throw new DatrisException("Search query cannot be empty")
        // The table and schema come from the request: each is looked up as
        // exactly the name given (a quoted identifier). Postgres has no empty
        // or NUL identifier, so those are refused here (400).
        def unusable(s: String): Boolean = s == null || s.isEmpty || s.indexOf('\u0000') >= 0
        if (unusable(table) || unusable(schema))
            throw new DatrisException("The pgvector table and schema must not be empty or contain NUL characters")

        val embeddingConfig = EmbeddingUtil.getConfig(embeddingSecretName)
        val queryEmbedding = EmbeddingUtil.generateVectors(List(query), embeddingConfig).head

        val pgSecret = SecretsRetrieverUtil.userSecret(postgresSecretName)
            .getOrElse(throw new DatrisException("PostgreSQL secret not found: " + postgresSecretName))
        val rawJdbcUrl = pgSecret.get("jdbcUrl")
        if (rawJdbcUrl == null) throw new DatrisException("'jdbcUrl' not found in pgvector secret: " + postgresSecretName)
        val jdbcUrl = rawJdbcUrl
        PostgresTlsGuard.validate(jdbcUrl, "pgvector")
        val username = Option(pgSecret.get("username")).getOrElse("postgres")
        val password = Option(pgSecret.get("password")).getOrElse("")

        logger.info("Searching pgvector table: " + schema + "." + table + " at " + LogRedactUtil.redactJdbcUrl(jdbcUrl))

        Class.forName("org.postgresql.Driver")
        val props = new Properties()
        props.setProperty("user", username)
        props.setProperty("password", password)

        var conn: Connection = null
        // Access ledger: from here the search reaches the store (StoreTouch).
        ai.datris.ledger.StoreTouch.reached()
        try {
            conn = DriverManager.getConnection(jdbcUrl, props)
            conn.setReadOnly(true)

            // A missing table answers no row here (to_regclass is null) and
            // then "No queryable columns found" below.
            // Dim guard: switching the embedding provider between ingest and
            // query (e.g. Ollama bge-m3 1024-dim → OpenAI text-embedding-3-small
            // 1536-dim) leaves the collection's stored vectors at the old dim.
            // Without this check, Postgres throws a raw "different vector
            // dimensions X and Y" exception that surfaces as a stack trace.
            val storedDimStmt = conn.prepareStatement(
                "SELECT atttypmod FROM pg_attribute " +
                    "WHERE attrelid = to_regclass(CAST(? AS text)) AND attname = 'embedding' AND NOT attisdropped"
            )
            storedDimStmt.setString(1, PgIdentifier.qualified(schema, table))
            val storedDim: Option[Int] =
                try {
                    val rs = storedDimStmt.executeQuery()
                    val v = if (rs.next()) Some(rs.getInt(1)) else None
                    rs.close()
                    v.filter(_ > 0)
                } finally storedDimStmt.close()

            storedDim.foreach { dim =>
                if (dim != queryEmbedding.length) {
                    // A refusal before any row is read: not a store failure.
                    ai.datris.ledger.StoreTouch.refused()
                    throw new DatrisException(
                        s"Vector dimension mismatch on $schema.$table: collection stores $dim-dim vectors but the current embedding model " +
                            s"('${embeddingConfig.model}' at ${embeddingConfig.endpoint}) produces ${queryEmbedding.length}-dim vectors. " +
                            s"Switch the embedding provider in Configuration to one that produces $dim-dim vectors, or re-ingest the collection under the current provider."
                    )
                }
            }

            // Discover columns (exclude id and embedding)
            val metaStmt = conn.prepareStatement(PGVectorSql.ColumnsSql)
            metaStmt.setString(1, schema)
            metaStmt.setString(2, table)
            val metaRs = metaStmt.executeQuery()
            val allColumns = new java.util.ArrayList[String]()
            while (metaRs.next()) {
                allColumns.add(metaRs.getString("column_name"))
            }
            metaRs.close()
            metaStmt.close()

            val columns = allColumns.asScala.filter(c => c != "id" && c != "embedding").toList
            if (columns.isEmpty)
                throw new DatrisException("No queryable columns found in table: " + schema + "." + table)

            // Build the vector search query
            val vectorStr = "[" + queryEmbedding.mkString(",") + "]"
            val sql = PGVectorSql.search(schema, table, columns, vectorStr, topK)

            val stmt = conn.createStatement()
            val rs = stmt.executeQuery(sql)
            val resultMeta = rs.getMetaData
            val columnCount = resultMeta.getColumnCount

            val results = new java.util.ArrayList[java.util.Map[String, Any]]()
            while (rs.next()) {
                val row = new java.util.LinkedHashMap[String, Any]()
                for (i <- 1 to columnCount) {
                    val colName = resultMeta.getColumnLabel(i)
                    if (colName == "similarity")
                        row.put("_score", rs.getDouble(i))
                    else
                        row.put(colName, rs.getObject(i))
                }
                results.add(row)
            }

            rs.close()
            stmt.close()

            logger.info("pgvector search returned " + results.size() + " results")
            results
        } finally {
            if (conn != null) conn.close()
        }
    }
}

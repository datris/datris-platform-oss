package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import io.milvus.v2.client.{ConnectConfig, MilvusClientV2}
import io.milvus.v2.service.vector.request.SearchReq
import io.milvus.v2.service.vector.request.data.FloatVec
import ai.datris.model.{DatrisEnvironment, DatrisException}
import org.slf4j.{Logger, LoggerFactory}

import scala.collection.JavaConverters._

object MilvusSearchUtil extends VectorSearchUtility {

    override def storeType: String = "milvus"
    override def tenantSecretName: String = DatrisEnvironment.current.milvusSecretName

    override def searchStore(
        query: String,
        container: String,
        embeddingSecretName: String,
        secretName: String,
        topK: Int,
        requestBody: java.util.Map[String, Any]
    ): java.util.List[java.util.Map[String, Any]] =
        search(query, container, embeddingSecretName, secretName, topK)
    private val logger: Logger = LoggerFactory.getLogger(getClass)

    def search(
        query: String,
        collection: String,
        embeddingSecretName: String,
        milvusSecretName: String,
        topK: Int = 5
    ): java.util.List[java.util.Map[String, Any]] = {

        if (query == null || query.trim.isEmpty)
            throw new DatrisException("Search query cannot be empty")

        val embeddingConfig = EmbeddingUtil.getConfig(embeddingSecretName)
        val queryEmbedding = EmbeddingUtil.generateVectors(List(query), embeddingConfig).head

        val milvusSecret = SecretsRetrieverUtil.userSecret(milvusSecretName)
            .getOrElse(throw new DatrisException("Milvus secret not found: " + milvusSecretName))
        val host = milvusSecret.get("host")
        if (host == null) throw new DatrisException("'host' not found in Milvus secret: " + milvusSecretName)
        val port = Option(milvusSecret.get("port")).getOrElse("19530")
        val apiKey = Option(milvusSecret.get("apiKey")).getOrElse("")

        logger.info("Searching Milvus collection: " + collection + " at " + host + ":" + port)

        // Access ledger: from here the search reaches the store (StoreTouch).
        ai.datris.ledger.StoreTouch.reached()
        val connectBuilder = ConnectConfig.builder().uri("http://" + host + ":" + port)
        if (apiKey.nonEmpty) connectBuilder.token(apiKey)
        val client = new MilvusClientV2(connectBuilder.build())

        try {
            val floatList = queryEmbedding.map(Float.box).toList.asJava
            val floatVec: io.milvus.v2.service.vector.request.data.BaseVector = new FloatVec(floatList)
            val vectorData: java.util.List[io.milvus.v2.service.vector.request.data.BaseVector] =
                java.util.Collections.singletonList(floatVec)
            val baseFields = List("text", "chunk_index", "source_pipeline", "filename")

            def doSearch(fields: List[String]) = {
                val searchReq = SearchReq.builder()
                    .collectionName(collection)
                    .data(vectorData)
                    .topK(topK)
                    .outputFields(fields.asJava)
                    .build()
                client.search(searchReq)
            }

            // Echo provenance payload fields (ProvenanceStamper) when present.
            // Collections created by the loader have dynamic fields enabled so
            // unknown names are legal; older/foreign collections may reject
            // them — fall back to the base field list.
            val searchResp =
                try doSearch(baseFields ++ ProvenanceStamper.AllFields)
                catch { case _: Exception => doSearch(baseFields) }
            val results = new java.util.ArrayList[java.util.Map[String, Any]]()

            searchResp.getSearchResults.asScala.foreach { resultList =>
                resultList.asScala.foreach { hit =>
                    val row = new java.util.LinkedHashMap[String, Any]()
                    val entity = hit.getEntity
                    entity.keySet().asScala.foreach { key =>
                        row.put(key, entity.get(key))
                    }
                    row.put("_score", hit.getScore.toDouble)
                    results.add(row)
                }
            }

            logger.info("Milvus search returned " + results.size() + " results")
            results
        } finally {
            client.close()
        }
    }
}

import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';

export interface QueryResponse {
  results: any[];
  count: number;
  /** Object-store reads only: the Iceberg snapshot the rows came from, as a
   *  decimal string (ids exceed 2^53). Null for other formats. */
  snapshotId?: string | null;
  snapshotTimestamp?: string | null;
  /** Object-store reads only, present only when files at the location that
   *  are not of the pipeline's format were left out: how many. The rows then
   *  do not cover every file at the location. */
  skippedFiles?: number;
}

/** Response of POST /api/v1/protect/reveal: one slot per input value, in order;
 *  a slot is null when that value could not be revealed (see `errors`). */
export interface RevealResponse {
  pipeline?: string;
  field?: string;
  values: (string | null)[];
  revealed: number;
  failed: number;
  errors: { index: number; message: string }[];
}

@Injectable({
  providedIn: 'root'
})
export class SearchService {
  constructor(private http: HttpClient) { }

  queryPostgres(sql: string, database: string, limit: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/query/postgres', { sql, database, limit });
  }

  queryMongodb(collection: string, filter: any, projection: any, limit: number, database?: string): Observable<QueryResponse> {
    const body: any = { collection, filter, projection, limit };
    if (database) body.database = database;
    return this.http.post<QueryResponse>('/api/v1/query/mongodb', body);
  }

  queryObjectstore(pipeline: string, limit: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/query/objectstore', { pipeline, limit });
  }

  /** Read-only SQL against the Databricks workspace the pipeline loads into.
   *  An empty `sql` makes the server preview the pipeline's destination table. */
  queryDatabricks(pipeline: string, sql: string, limit: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/query/databricks', { pipeline, sql, limit });
  }

  /** Read-only SQL against the Snowflake account the pipeline loads into.
   *  An empty `sql` makes the server preview the pipeline's destination table. */
  querySnowflake(pipeline: string, sql: string, limit: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/query/snowflake', { pipeline, sql, limit });
  }

  /** Read-only T-SQL (SELECT / WITH) against the SQL Server database the
   *  pipeline loads into. An empty `sql` makes the server preview the
   *  pipeline's destination table. */
  querySqlServer(pipeline: string, sql: string, limit: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/query/sqlserver', { pipeline, sql, limit });
  }

  /** Field-protection reveal (at most 1000 values per call; the server audits
   *  each call and enforces protect:reveal). */
  reveal(pipeline: string, field: string, values: string[]): Observable<RevealResponse> {
    return this.http.post<RevealResponse>('/api/v1/protect/reveal', { pipeline, field, values });
  }

  getPipelines(): Observable<any[]> {
    return this.http.get<any[]>('/api/v1/pipelines');
  }

  searchQdrant(query: string, collection: string, embeddingSecretName: string, qdrantSecretName: string, topK: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/search/qdrant', { query, collection, embeddingSecretName, qdrantSecretName, topK });
  }

  searchWeaviate(query: string, className: string, embeddingSecretName: string, weaviateSecretName: string, topK: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/search/weaviate', { query, className, embeddingSecretName, weaviateSecretName, topK });
  }

  searchMilvus(query: string, collection: string, embeddingSecretName: string, milvusSecretName: string, topK: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/search/milvus', { query, collection, embeddingSecretName, milvusSecretName, topK });
  }

  searchChroma(query: string, collection: string, embeddingSecretName: string, chromaSecretName: string, topK: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/search/chroma', { query, collection, embeddingSecretName, chromaSecretName, topK });
  }

  searchPgvector(query: string, table: string, schema: string, embeddingSecretName: string, postgresSecretName: string, topK: number): Observable<QueryResponse> {
    return this.http.post<QueryResponse>('/api/v1/search/pgvector', { query, table, schema, embeddingSecretName, postgresSecretName, topK });
  }

  getPostgresDatabases(): Observable<string[]> {
    return this.http.get<string[]>('/api/v1/metadata/postgres/databases');
  }

  getPostgresSchemas(database: string): Observable<string[]> {
    return this.http.get<string[]>('/api/v1/metadata/postgres/schemas?database=' + encodeURIComponent(database));
  }

  getPostgresTables(database: string, schema: string, vectorOnly: boolean = false): Observable<string[]> {
    let url = '/api/v1/metadata/postgres/tables?database=' + encodeURIComponent(database) + '&schema=' + encodeURIComponent(schema);
    if (vectorOnly) url += '&vectorOnly=true';
    return this.http.get<string[]>(url);
  }

  getPostgresColumns(database: string, schema: string, table: string): Observable<any[]> {
    return this.http.get<any[]>('/api/v1/metadata/postgres/columns?database=' + encodeURIComponent(database) + '&schema=' + encodeURIComponent(schema) + '&table=' + encodeURIComponent(table));
  }

  getMongoDatabases(): Observable<string[]> {
    return this.http.get<string[]>('/api/v1/metadata/mongodb/databases');
  }

  getMongoCollections(database?: string): Observable<string[]> {
    const params = database ? '?database=' + encodeURIComponent(database) : '';
    return this.http.get<string[]>('/api/v1/metadata/mongodb/collections' + params);
  }

  aiAnswer(query: string, context: string): Observable<any> {
    return this.http.post<any>('/api/v1/ai/answer', { query, context });
  }
}

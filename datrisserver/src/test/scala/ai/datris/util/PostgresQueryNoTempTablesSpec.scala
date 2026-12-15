package ai.datris.util

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.ledger.SqlTables
import org.scalatest.funsuite.AnyFunSuite

/** Docker E2E finding A1, lead ruling: PostgreSQL searches `pg_temp` before
  * every other schema, so a temporary table could shadow a Datris table on
  * `/query/postgres` and `/query/natural`. It cannot exist there: every read
  * runs in a transaction set READ ONLY on the server (PostgreSQL refuses
  * CREATE TEMP TABLE and SELECT INTO in one), is rolled back, and the
  * connection is reset with DISCARD ALL (which drops temporary tables)
  * before the pool hands it out again. */
class PostgresQueryNoTempTablesSpec extends AnyFunSuite {

    test("every query transaction is read-only on the server and the session is discarded after it") {
        assert(PostgresQueryUtil.transactionSetup(30).head == "SET TRANSACTION READ ONLY")
        assert(PostgresQueryUtil.SessionReset == "DISCARD ALL")
    }

    test("a statement that would create a temporary table is refused before it reaches the store, or is not a query to the ledger") {
        for (sql <- Seq("CREATE TEMP TABLE orders AS SELECT 1", "WITH x AS (SELECT 1) CREATE TEMPORARY TABLE orders AS SELECT * FROM x")) {
            val e = intercept[ai.datris.model.DatrisException](PostgresQueryUtil.validateQuery(sql))
            assert(e.getMessage.contains("CREATE") || e.getMessage.contains("Only SELECT"), e.getMessage)
        }
        // SELECT ... INTO passes the validator; the read-only transaction refuses it, and the
        // ledger never records it as a read of a table.
        assert(SqlTables.tablesRead("SELECT * INTO TEMP orders FROM public.orders", "postgres").isLeft)
    }
}

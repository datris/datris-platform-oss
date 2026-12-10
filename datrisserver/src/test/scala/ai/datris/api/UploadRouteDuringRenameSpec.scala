package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.controller.StreamNotifierSeams
import ai.datris.controller.StreamNotifierSeams.StoreLessStatusUtil
import ai.datris.model._
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.web.multipart.MultipartFile

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, File, InputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.collection.JavaConverters._

/** plans/stories/pipeline-rename-during-tap-run.md, review round 1, findings
  * 1, 7 and 9: `POST /api/v1/pipeline/upload` called for real, through its
  * store / notifier seam (`FileUploadAPIController.io`) and a real
  * StreamNotifier whose config read finds the pipeline gone (a rename or a
  * delete landing after the route's own check).
  *  - single file, renamed: 409 naming the new name, no job listed;
  *  - a caller who may not see or upload into the new pipeline: the
  *    not-registered answer, the new name never told;
  *  - an archive whose pipeline goes after its first entry was handed on:
  *    the answer says how many entries already went in. */
class UploadRouteDuringRenameSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val root: Path = Files.createTempDirectory("upload-route-during-rename-spec")
    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(tempDir = root.toString, useApiKeys = false)
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        GlobalStateFixture.installEnv(env)
    }

    override def afterEach(): Unit = {
        FileUploadAPIController.io = FileUploadAPIController.ProductionIO
        GlobalStateFixture.installEnv(savedValues)
    }

    private def pipeline(name: String, catalog: String = "Sales", previous: Seq[String] = Nil): PipelineConfig = PipelineConfig(
        name = name,
        catalog = catalog,
        createdByKeyLabel = "someone",
        previousNames = if (previous.isEmpty) null else new java.util.ArrayList[String](previous.asJava),
        source = Source(
            schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField]()),
            fileAttributes = FileAttributes(jsonAttributes = JsonAttributes())
        ),
        destination = Destination(database = Database(dbName = "datris", schema = "public", table = "rn_rows", usePostgres = true))
    )

    private def part(name: String, bytes: Array[Byte]): MultipartFile = new MultipartFile {
        override def getName: String = "file"
        override def getOriginalFilename: String = name
        override def getContentType: String = "application/octet-stream"
        override def isEmpty: Boolean = bytes.isEmpty
        override def getSize: Long = bytes.length.toLong
        override def getBytes: Array[Byte] = bytes
        override def getInputStream: InputStream = new ByteArrayInputStream(bytes)
        override def transferTo(dest: File): Unit = { Files.write(dest.toPath, bytes); () }
    }

    private def zip(entries: (String, String)*): Array[Byte] = {
        val out = new ByteArrayOutputStream()
        val z = new ZipOutputStream(out)
        entries.foreach { case (n, c) => z.putNextEntry(new ZipEntry(n)); z.write(c.getBytes(StandardCharsets.UTF_8)); z.closeEntry() }
        z.close()
        out.toByteArray
    }

    /** The route over `stored` (what the route's own check reads), `all` (the
      * listing after the rename) and a notifier whose config read answers
      * `notifierRead` (call index -> config). */
    private def install(stored: PipelineConfig, all: Seq[PipelineConfig], notifierRead: Int => PipelineConfig): Unit = {
        val reads = new AtomicInteger(0)
        val su = new StoreLessStatusUtil(new ConcurrentHashMap[String, String]())
        val notifier = StreamNotifierSeams
            .notifier(su, (_: String) => notifierRead(reads.getAndIncrement()), (_: String, _: PipelineMetadata) => ())
            .getOrElse(fail(StreamNotifierSeams.SeamMissing))
        FileUploadAPIController.io = FileUploadAPIController.UploadIO(_ => stored, () => all, () => notifier, (_, _) => ())
    }

    private def errorOf(body: String): String = JsonParser.parseString(body).getAsJsonObject.get("error").getAsString

    private def jobs: List[JobContext] = GlobalJobContext.synchronized(GlobalJobContext.getAll.toList)

    test("a single-file upload whose pipeline is renamed after the route's check answers 409 naming the new name; no job is listed") {
        install(pipeline("rn_p"), Seq(pipeline("rn_q", previous = Seq("rn_p"))), _ => null)
        val req = ScopeDenialFixtures.request(null, "POST", "/api/v1/pipeline/upload")._1
        val before = jobs
        val r = new FileUploadAPIController().uploadRawFile(null, part("rows.json", """[{"id":1}]""".getBytes(StandardCharsets.UTF_8)), "rn_p", null, req)
        assert(r.getStatusCode.value == 409, r.toString)
        assert(
            errorOf(r.getBody) == "Pipeline rn_p was renamed to rn_q while this upload was in progress; nothing was loaded. Send the file to rn_q.",
            r.getBody
        )
        assert(jobs == before, "no job was listed")
    }

    test("a caller who may not upload into the new pipeline gets the not-registered answer; the new name is not told") {
        // rn_q is in Finance; the key reads and runs Sales only.
        install(pipeline("rn_p"), Seq(pipeline("rn_q", catalog = "Finance", previous = Seq("rn_p"))), _ => null)
        val key = ScopeDenialFixtures.key("sales-agent", "pipeline:read:catalog=Sales", "pipeline:run:catalog=Sales")
        val req = ScopeDenialFixtures.request(key, "POST", "/api/v1/pipeline/upload")._1
        val r = new FileUploadAPIController().uploadRawFile(null, part("rows.json", """[{"id":1}]""".getBytes(StandardCharsets.UTF_8)), "rn_p", null, req)
        assert(r.getStatusCode.value == 500, r.toString)
        assert(errorOf(r.getBody) == "Pipeline 'rn_p' is not registered. Use POST /api/v1/pipeline to register it first.", r.getBody)
        assert(!r.getBody.contains("rn_q"), r.getBody)
    }

    test("an archive whose pipeline goes after its first entry says how many entries were already submitted") {
        val p = pipeline("rn_p")
        install(p, Seq(pipeline("rn_q", previous = Seq("rn_p"))), i => if (i == 0) p else null)
        val req = ScopeDenialFixtures.request(null, "POST", "/api/v1/pipeline/upload")._1
        val before = jobs
        try {
            val archive = zip("a.json" -> """[{"id":1}]""", "b.json" -> """[{"id":2}]""")
            val r = new FileUploadAPIController().uploadRawFile(null, part("rows.zip", archive), "rn_p", null, req)
            assert(r.getStatusCode.value == 500, r.toString)
            assert(
                errorOf(r.getBody) == "Pipeline: rn_p is not configured in the NoSQL database; 1 of 2 file(s) were already submitted before it was " +
                    "renamed or deleted, and the rest were not.",
                r.getBody
            )
            assert(jobs.size == before.size + 1, "the first entry's job was listed")
        } finally {
            val added = jobs.filterNot(before.contains)
            GlobalJobContext.synchronized(GlobalJobContext.getAll --= added)
            added.foreach(j => ai.datris.util.StagingArea.delete(j.pipelineToken))
        }
    }
}

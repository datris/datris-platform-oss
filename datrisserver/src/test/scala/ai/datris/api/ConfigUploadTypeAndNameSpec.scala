package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.config.TenantInterceptor
import ai.datris.model._
import ai.datris.util.{APIKeyValidator, InMemoryUserDb}
import jakarta.servlet.http.HttpServletRequest
import org.mockito.Mockito.{mock, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** Story: Pipeline editor: uploading a validation schema file works for the
  * people who may edit the pipeline (plans/stories/editor-schema-file-upload.md).
  *
  * Once `pipeline:update` passes the route gate, the handler's type check is
  * what keeps such a caller from storing a javascript file. These cases pin
  * that no spelling of `type` other than exactly `validation-schema` reaches
  * the write for a caller without `config:write`, that the value checked is
  * the value the storage key is built from, and that no file name escapes
  * the `validation-schema/` prefix. */
class ConfigUploadTypeAndNameSpec extends AnyFunSuite with BeforeAndAfterEach {

    import ConfigAPIController.{uploadConfigWith, uploadTypeFrom, UploadConfigDeps}

    private var savedEnv: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedEnv = DatrisEnvironment.values
        val e = InMemoryUserDb.env()
        DatrisEnvironment.init(e)
        TenantContext.set(e)
    }

    override def afterEach(): Unit = {
        UserContext.clear()
        TenantContext.clear()
        DatrisEnvironment.values = savedEnv
    }

    private class FakeDeps extends UploadConfigDeps {
        val written = mutable.ArrayBuffer[(String, String)]()
        override def pipelines(): Seq[PipelineConfig] = Nil
        override def write(bucket: String, key: String, bytes: Array[Byte]): Unit = written += ((bucket, key))
    }

    private val editor = APIKeyValidator.resolveFromSession(User("ed", "h", User.RoleEditor, null, null, null))
    private val author = ResolvedKey(None, "author", Capability.parseList(Seq("pipeline:read", "pipeline:update")), isLegacyFullAccess = false)

    private def req(rk: ResolvedKey): HttpServletRequest = {
        val r = mock(classOf[HttpServletRequest])
        when(r.getMethod).thenReturn("POST")
        when(r.getRequestURI).thenReturn("/api/v1/config/upload")
        when(r.getAttribute(TenantInterceptor.ResolvedKeyAttr)).thenAnswer(_ => rk)
        r
    }

    test("the upload type is the one value given; a repeated or conflicting type is a value no valid type equals") {
        assert(uploadTypeFrom(null) == null)
        assert(uploadTypeFrom(Array()) == null)
        assert(uploadTypeFrom(Array("validation-schema")) == "validation-schema")
        assert(uploadTypeFrom(Array("validation-schema", "javascript")) == "validation-schema,javascript")
        assert(uploadTypeFrom(Array("javascript", "validation-schema")) == "javascript,validation-schema")
        assert(uploadTypeFrom(Array("validation-schema", "validation-schema")) == "validation-schema,validation-schema")
        assert(uploadTypeFrom(Array(" javascript ")) == " javascript ")
    }

    test("no spelling of type other than exactly validation-schema reaches the write for a caller without config:write") {
        val spellings: Seq[String] = Seq(
            null,
            "",
            " ",
            "javascript",
            "JavaScript",
            "JAVASCRIPT",
            " javascript",
            "javascript ",
            "Validation-Schema",
            " validation-schema",
            "validation-schema ",
            "validation-schema,javascript",
            "javascript,validation-schema",
            "validation-schema,validation-schema",
            "validation-schema/../javascript",
            "../javascript",
            "tap-scripts"
        )
        for (rk <- Seq(editor, author); t <- spellings) {
            val d = new FakeDeps
            val r = uploadConfigWith(req(rk), t, "transform.js", "x".getBytes("UTF-8"), d)
            withClue(s"${rk.label}, type '${String.valueOf(t)}': ") {
                assert(Set(400, 403).contains(r.getStatusCode.value), r.getBody)
                assert(d.written.isEmpty, d.written)
            }
        }
        // the one accepted spelling writes under validation-schema/ only
        val d = new FakeDeps
        val ok = uploadConfigWith(req(editor), "validation-schema", "transform.js", "x".getBytes("UTF-8"), d)
        assert(ok.getStatusCode.value == 200, ok.getBody)
        assert(d.written.toList.map(_._2) == List("validation-schema/transform.js"))
    }

    test("a file name never escapes validation-schema/: paths are reduced to their last segment, traversal and odd characters are refused") {
        val reduced = Seq(
            "orders.json" -> "orders.json",
            "../orders.json" -> "orders.json",
            "../../tap-scripts/x.py" -> "x.py",
            "javascript/evil.js" -> "evil.js",
            "..\\javascript\\evil.js" -> "evil.js",
            "/abs/path/orders.xsd" -> "orders.xsd",
            "a..b.json" -> "a..b.json",
            ".hidden" -> ".hidden"
        )
        reduced.foreach { case (name, base) =>
            val d = new FakeDeps
            val r = uploadConfigWith(req(editor), "validation-schema", name, "x".getBytes("UTF-8"), d)
            withClue(s"'$name': ") {
                assert(r.getStatusCode.value == 200, r.getBody)
                assert(d.written.toList.map(_._2) == List("validation-schema/" + base))
            }
        }
        val refused = Seq(null, "", "/", "//", ".", "..", "../", "a/..", "x\\..", "a b.json", "%2e%2e", "orders.json;", "ü.json", "a\u0000.json")
        refused.foreach { name =>
            val d = new FakeDeps
            val r = uploadConfigWith(req(editor), "validation-schema", name, "x".getBytes("UTF-8"), d)
            withClue(s"'${String.valueOf(name)}': ") {
                assert(r.getStatusCode.value == 400, r.getBody)
                assert(d.written.isEmpty)
            }
        }
    }
}

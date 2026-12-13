package com.bromano.mobile.perf.faults

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosFaultProcessorTest {
    @TempDir
    lateinit var output: Path

    @Test
    fun `PID reuse is rejected and verified extension code keeps its read attribution`() {
        val root = output.resolve("Example.app")
        val executable = root.resolve("PlugIns/Widget.appex/Widget")
        Files.createDirectories(executable.parent)
        Files.write(executable, IosMachOTest.machoFixture())
        Json.write(
            output.resolve("capture_metadata.json"),
            mapOf(
                "schema_version" to 1,
                "target_pid" to 42,
                "app_binary_name" to "Example",
                "app_bundle_root" to root.toString(),
                "settle_seconds" to 3.0,
            ),
        )

        fun row(
            name: String,
            time: Long,
            address: String,
        ): String =
            """
            <row><start-time>$time</start-time><duration>100</duration><vm-op fmt="File Backed Page In">1</vm-op>
            <address>$address</address><size-in-bytes>16384</size-in-bytes>
            <thread fmt="Main"><tid>7</tid><process fmt="$name"><pid>42</pid></process></thread>
            <process fmt="$name"><pid>42</pid></process><tagged-backtrace>
            <frame name="widgetInitialize" addr="0x200000220"><binary name="Widget" path="$executable"
            UUID="${IosMachOTest.TEST_UUID}" arch="arm64" load-addr="0x200000000"/></frame>
            </tagged-backtrace></row>
            """.trimIndent()
        Files.writeString(
            output.resolve("virtual-memory.xml"),
            "<trace-query-result><node>" +
                row("Unrelated", 1, "8589935120") + row("Example (42)", 1000000, "8589935120") +
                row("Example", 2000000, "8589935248") + row("", 3000000, "18446744073709551615") +
                "</node></trace-query-result>",
        )

        IosFaultProcessor().process(output)

        val events = Csv.read(output.resolve("page_fault_events.csv"))
        assertEquals(3, events.size)
        assertEquals("0.0", events.first()["time_since_first_fault_ms"])
        assertEquals("__TEXT,__text", events[0]["read_section"])
        assertEquals("true", events[0]["read_file_is_bundle_owned"])
        assertEquals("__TEXT,__const", events[1]["read_section"])
        assertEquals("false", events[1]["read_section_is_code"])
        assertEquals("0xffffffffffffffff", events[2]["address_hex"])
        assertEquals(1, Csv.read(output.resolve("major_page_fault_code_summary.csv")).size)
        val stack = Json.mapper.readValue(events[0].getValue("stack_frames_json"), List::class.java)
        assertEquals(true, (stack.first() as Map<*, *>)["app"])
        val run = IosFaultReport(output).reportRun(output)
        val reportEvents = run["events"] as List<*>
        assertEquals(false, (reportEvents.last() as Map<*, *>)["addressPlot"])
        val sources = run["sources"] as Map<*, *>
        assertEquals(2, ((sources[executable.toString()] as Map<*, *>)["boundaries"] as List<*>).size)
    }

    @Test
    fun `launch phases share the first fault clock and retain only observed target intervals`() {
        Json.write(
            output.resolve("capture_metadata.json"),
            mapOf("schema_version" to 1, "target_pid" to 42, "app_binary_name" to "App", "settle_seconds" to 0.010),
        )

        fun period(
            start: Int,
            duration: String,
            name: String,
            process: Int = 1,
        ) = """
            <row><start-time>${start}000000</start-time><duration>$duration</duration>
            <process ref="$process"/><app-period fmt="Launching - $name"/></row>
            """.trimIndent()

        Files.writeString(
            output.resolve("virtual-memory.xml"),
            """
            <trace-query-result><node>
              <process id="1" fmt="App (42)"><pid>42</pid></process>
              <process id="2" fmt="Other (42)"><pid>42</pid></process>
              <process id="3" fmt="App"><pid>99</pid></process>
              ${period(8, "7000000", "Outer")}
              ${period(11, "1000000", "Inner")}
              ${period(15, "1000000", "Wrong PID", 3)}
              ${period(15, "1000000", "Wrong image", 2)}
              ${period(16, "18446744073709551615", "Open")}
              ${period(17, "5000000", "Rendering")}
            </node><node>
              <row><start-time>10000000</start-time><duration>500</duration><process ref="1"/>
              <vm-op fmt="Page Cache Hit"/><size-in-bytes>16384</size-in-bytes></row>
            </node></trace-query-result>
            """.trimIndent(),
        )
        IosFaultProcessor().process(output)
        val phases = Json.readMap(output.resolve("capture_metadata.json"))["phases"] as List<*>
        assertEquals(
            listOf("Outer", "Inner", "Outer", "Rendering"),
            phases.map { (it as Map<*, *>)["name"].toString().removePrefix("Launching - ") },
        )
        assertEquals(listOf(0.0, 1.0, 2.0, 7.0), phases.map { (it as Map<*, *>)["startMs"] })
        assertEquals(listOf(1.0, 2.0, 5.0, 10.0), phases.map { (it as Map<*, *>)["endMs"] })
    }

    @Test
    fun `exclude the Simulator launcher address space only when its thread hands off to dyld`() {
        val app = Files.createDirectory(output.resolve("App.app"))
        val oldImage = Files.write(output.resolve("dyld_sim"), IosMachOTest.machoFixture())
        val library = Files.write(app.resolve("Startup.dylib"), IosMachOTest.machoFixture())
        Json.write(
            output.resolve("capture_metadata.json"),
            mapOf(
                "schema_version" to 1,
                "target_kind" to "simulator",
                "target_pid" to 42,
                "app_binary_name" to "App",
                "app_bundle_root" to app.toString(),
                "settle_seconds" to 1.0,
            ),
        )

        fun row(
            time: Int,
            tid: Int,
            path: String,
            image: Path,
        ) = """
            <row><start-time>$time</start-time><duration>10</duration><vm-op fmt="File Backed Page In"/>
              <address>8589935248</address><size-in-bytes>16384</size-in-bytes>
              <thread><tid>$tid</tid></thread><process fmt="App (42)"><pid>42</pid></process>
              <tagged-backtrace>
                <frame><binary path="$path"/></frame>
                <frame><binary path="$image" UUID="${IosMachOTest.TEST_UUID}" arch="arm64" load-addr="0x200000000"/></frame>
              </tagged-backtrace>
            </row>
            """.trimIndent()

        val launch = row(1, 7, "/runtime/usr/libexec/xpcproxy_sim", oldImage)
        val target = row(100, 8, "/usr/lib/dyld", library)
        val xml = output.resolve("virtual-memory.xml")
        Files.writeString(xml, "<node>$launch$target</node>")
        IosFaultProcessor().process(output)
        val first = Csv.read(output.resolve("page_fault_events.csv")).single()
        assertEquals("0.0", first["time_since_first_fault_ms"])
        assertEquals(library.toString(), first["read_file"])
        assertEquals("__TEXT,__const", first["read_section"])
        assertEquals("[]", first["read_code_json"])
        assertEquals(1, Json.readMap(output.resolve("page_fault_stats.json"))["excluded_launcher_events"])

        val concurrent = row(200, 7, "/usr/lib/dyld", oldImage)
        Files.writeString(xml, "<node>$launch$target$concurrent</node>")
        IosFaultProcessor().process(output)
        val rows = Csv.read(output.resolve("page_fault_events.csv"))
        assertEquals(3, rows.size)
        assertTrue(rows.all { it["read_file"].isNullOrBlank() })
    }

    @Test
    fun `filters exact pid and recommends only bundle-owned faulting binaries`() {
        Json.write(
            output.resolve("capture_metadata.json"),
            mapOf(
                "schema_version" to 1,
                "target_pid" to 42,
                "app_binary_name" to "Example",
                "app_bundle_root" to "/tmp/Example.app",
                "settle_seconds" to 3.0,
            ),
        )
        Files.writeString(
            output.resolve("virtual-memory.xml"),
            """
            <?xml version="1.0"?>
            <trace-query-result><node>
              <row>
                <start-time id="t1">1000000</start-time><duration>100</duration>
                <vm-op id="major" fmt="File Backed Page In">1</vm-op><address>4294971392</address>
                <size-in-bytes id="size">16384</size-in-bytes>
                <thread id="thread" fmt="Main"><tid>7</tid><process id="app" fmt="Example (42)"><pid>42</pid></process></thread>
                <process ref="app"/>
                <tagged-backtrace><backtrace>
                  <frame name="systemLeaf" addr="0x1"><binary name="System" path="/System/System"/></frame>
                  <frame name="appCaller" addr="0x2"><binary name="Example" path="/tmp/Example.app/Example"/></frame>
                </backtrace></tagged-backtrace>
              </row>
              <row>
                <start-time>2000000</start-time><duration>200</duration><vm-op ref="major"/>
                <address>4294987776</address><size-in-bytes ref="size"/><thread ref="thread"/><process ref="app"/>
                <tagged-backtrace><backtrace>
                  <frame name="frameworkLeaf" addr="0x3"><binary name="Feature" path="/tmp/Example.app/Frameworks/Feature.framework/Feature"/></frame>
                  <frame name="appCaller" addr="0x4"><binary name="Example" path="/tmp/Example.app/Example"/></frame>
                </backtrace></tagged-backtrace>
              </row>
              <row>
                <start-time>3000000</start-time><duration>200</duration><vm-op fmt="Page Cache Hit">2</vm-op>
                <address>4295004160</address><size-in-bytes ref="size"/><thread ref="thread"/><process ref="app"/>
                <tagged-backtrace><backtrace>
                  <frame name="otherLeaf" addr="0x5"><binary name="Feature" path="/tmp/Other.app/Frameworks/Feature.framework/Feature"/></frame>
                </backtrace></tagged-backtrace>
              </row>
              <row>
                <start-time>4000000</start-time><duration>200</duration><vm-op ref="major"/>
                <address>4295020544</address><size-in-bytes ref="size"/>
                <thread fmt="Other"><tid>8</tid><process id="other" fmt="Example (420)"><pid>420</pid></process></thread>
                <process ref="other"/>
              </row>
            </node></trace-query-result>
            """.trimIndent(),
        )

        IosFaultProcessor().process(output)

        val events = Csv.read(output.resolve("page_fault_events.csv"))
        val summaries = Csv.read(output.resolve("major_page_fault_code_summary.csv"))
        assertEquals(3, events.size)
        assertEquals(setOf("42"), events.map { it["pid"] }.toSet())
        assertEquals(listOf("systemLeaf [System]", "appCaller [Example]"), events.first().getValue("stack").split(" ← "))
        assertEquals("false", events[0]["faulting_binary_is_bundle_owned"])
        assertEquals("true", events[1]["faulting_binary_is_bundle_owned"])
        assertEquals("false", events[2]["faulting_binary_is_bundle_owned"])
        // App-owned caller/leaf is not enough without a verified instruction-bearing read section.
        assertTrue(summaries.isEmpty())
        assertFalse(summaries.any { it["faulting_frame"] == "systemLeaf" })
        assertTrue(Json.readMap(output.resolve("capture_metadata.json"))["processing_engine"] == "kotlin")
    }

    @Test
    fun `a system stack can fault an app dylib identified later in the same process`() {
        val app = Files.createDirectories(output.resolve("App.app"))
        val local = Files.createDirectories(app.resolve("Frameworks")).resolve("Startup.dylib")
        Files.write(local, IosMachOTest.machoFixture())
        val remote = "/device/App.app/Frameworks/Startup.dylib"
        Json.write(
            output.resolve("capture_metadata.json"),
            mapOf(
                "schema_version" to 1,
                "target_pid" to 42,
                "app_binary_name" to "App",
                "settle_seconds" to 1.0,
            ),
        )
        Files.writeString(
            output.resolve("virtual-memory.xml"),
            """
            <trace-query-result><node>
              <row><start-time>100</start-time><duration>10</duration><vm-op fmt="File Backed Page In"/>
                <address>8589934592</address><size-in-bytes>16384</size-in-bytes>
                <process id="app" fmt="App (42)"><pid>42</pid></process>
                <tagged-backtrace><frame name="loader"><binary path="/system/dyld"/></frame></tagged-backtrace>
              </row>
              <row><start-time>200</start-time><duration>10</duration><vm-op fmt="Page Cache Hit"/>
                <address>8589935248</address><size-in-bytes>16384</size-in-bytes><process ref="app"/>
                <tagged-backtrace>
                  <frame name="later"><binary name="Startup.dylib" path="$remote"
                     UUID="${IosMachOTest.TEST_UUID}" arch="arm64" load-addr="0x200000000"/></frame>
                  <frame name="alias"><binary name="Startup.dylib" path="/device/App.app/./Frameworks/Startup.dylib"
                     UUID="${IosMachOTest.TEST_UUID}" arch="arm64" load-addr="0x200000000"/></frame>
                  <frame name="main"><binary name="App" path="/device/App.app/./App"/></frame>
                </tagged-backtrace>
              </row>
            </node></trace-query-result>
            """.trimIndent(),
        )
        IosFaultProcessor().process(output, app)
        val first = Csv.read(output.resolve("page_fault_events.csv")).first()
        assertEquals("loader", first["faulting_frame"])
        assertEquals("false", first["faulting_binary_is_bundle_owned"])
        assertEquals(remote, first["read_file"])
        val page = Csv.read(output.resolve("major_page_fault_code_summary.csv")).single()
        assertEquals(remote, page["read_file"])
        assertEquals("0", page["page_offset"])
        assertEquals("""["_launch"]""", page["read_page_code_json"])
        val events = IosFaultReport(output).reportRun(output)["events"] as List<*>
        val header = events.first() as Map<*, *>
        assertEquals(listOf("_launch"), header["pageCode"])
        assertEquals(1, header["pageCodeCount"])
        assertEquals(emptyList<String>(), header["code"])
        assertEquals("__TEXT", header["segment"])
        assertEquals(false, (events.last() as Map<*, *>)["isCode"])
    }

    @Test
    fun `physical fallback does not claim an unrelated app framework`() {
        val capture = output.resolve("physical")
        Files.createDirectories(capture)
        Json.write(
            capture.resolve("capture_metadata.json"),
            mapOf(
                "schema_version" to 1,
                "target_pid" to 42,
                "app_binary_name" to "Example",
                "app_bundle_root" to "",
                "settle_seconds" to 1.0,
            ),
        )
        Files.writeString(
            capture.resolve("virtual-memory.xml"),
            """
            <?xml version="1.0"?>
            <trace-query-result><node><row>
              <start-time>1000000</start-time><duration>100</duration>
              <vm-op fmt="File Backed Page In">1</vm-op><address>4294971392</address>
              <size-in-bytes>16384</size-in-bytes>
              <thread fmt="Main"><tid>7</tid><process fmt="Example (42)"><pid>42</pid></process></thread>
              <process fmt="Example (42)"><pid>42</pid></process>
              <tagged-backtrace><backtrace>
                <frame name="unrelatedLeaf" addr="0x1"><binary name="Feature" path="/tmp/Other.app/Frameworks/Feature.framework/Feature"/></frame>
              </backtrace></tagged-backtrace>
            </row></node></trace-query-result>
            """.trimIndent(),
        )

        IosFaultProcessor().process(capture)

        val event = Csv.read(capture.resolve("page_fault_events.csv")).single()
        assertEquals("false", event["faulting_binary_is_bundle_owned"])
        assertTrue(Csv.read(capture.resolve("major_page_fault_code_summary.csv")).isEmpty())
    }
}

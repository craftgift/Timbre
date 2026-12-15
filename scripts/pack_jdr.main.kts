#!/usr/bin/env kotlin
// kotlin scripts/pack_jdr.main.kts samples/demo-source demo.jdr
import java.io.File
import kotlin.system.exitProcess

require(args.size == 2) { "用法: pack_jdr.main.kts <目录> <输出.jdr>" }
val packer = File(__FILE__.absoluteFile.parentFile, "pack_jdr.py")
val python = System.getenv("PYTHON") ?: if (File.separatorChar == '\\') "python" else "python3"
val result = ProcessBuilder(python, packer.path, args[0], args[1]).inheritIO().start().waitFor()
if (result != 0) exitProcess(result)

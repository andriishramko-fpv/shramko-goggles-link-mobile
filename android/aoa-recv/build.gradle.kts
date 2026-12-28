// Shramko Goggles Link Mobile - the Goggles 3 AOA liveview receiver (pure Kotlin/JVM).
//
// The phone-side receiver's core (#19 step 3): the LogicLink tunnel demultiplexer and the
// receiver that reconstructs the H.264 access units from the video channel. No Android types,
// no UsbManager, no sockets, so the JVM tests run on any computer. The Android glue -- the AOA
// USB discovery, the MediaCodec decode into a SurfaceView and the MediaMuxer record-copy --
// feeds this and consumes its access units and control frames
// (docs/research/goggles3-aoa-liveview-protocol.md).
plugins {
    kotlin("jvm") version "1.9.24"
}

repositories {
    mavenCentral()
}

dependencies {
    // JUnit 4: the module is pure JVM, so the tests need no Android instrumentation.
    testImplementation("junit:junit:4.13.2")
}
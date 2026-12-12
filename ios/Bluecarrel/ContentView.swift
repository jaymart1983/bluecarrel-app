import SwiftUI

struct ContentView: View {
    @EnvironmentObject private var ble: ReaderBleManager
    @EnvironmentObject private var catalog: OpdsCatalogStore

    var body: some View {
        TabView {
            libraryTab
                .tabItem { Label("Library", systemImage: "books.vertical") }
            storeTab
                .tabItem { Label("Sources", systemImage: "globe") }
            readerTab
                .tabItem { Label("X4 Pro", systemImage: "dot.radiowaves.left.and.right") }
        }
    }

    private var libraryTab: some View {
        NavigationStack {
            List {
                if catalog.importedFiles.isEmpty {
                    ContentUnavailableView(
                        "No Books Yet",
                        systemImage: "book.closed",
                        description: Text("Import EPUB or Readium LCP (.lcpl) files from Files, AirDrop, or browse a connected OPDS catalog.")
                    )
                } else {
                    ForEach(catalog.importedFiles, id: \.self) { filename in
                        Label(filename, systemImage: "book")
                    }
                }
            }
            .navigationTitle("Bluecarrel")
        }
    }

    private var storeTab: some View {
        NavigationStack {
            List {
                Section("Book Sources") {
                    ForEach(catalog.sources) { src in
                        Button {
                            Task { await catalog.fetchOpds2(src) }
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(src.name).font(.headline)
                                Text(src.url).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
                if let msg = catalog.statusMessage {
                    Section("Status") {
                        Text(msg).font(.footnote).foregroundStyle(.secondary)
                    }
                }
                if !catalog.books.isEmpty {
                    Section("Catalog") {
                        ForEach(catalog.books) { book in
                            VStack(alignment: .leading, spacing: 2) {
                                Text(book.title).font(.headline)
                                Text(book.author).font(.subheadline).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            .navigationTitle("Book Sources")
        }
    }

    private var readerTab: some View {
        NavigationStack {
            List {
                Section("Xteink X4 Pro (Bluetooth LE)") {
                    HStack {
                        Text("Status")
                        Spacer()
                        Text(ble.state.rawValue).foregroundStyle(.secondary)
                    }
                    if let name = ble.discoveredName {
                        HStack {
                            Text("Reader")
                            Spacer()
                            Text(name).foregroundStyle(.secondary)
                        }
                    }
                    if ble.state == .connected {
                        Button("Disconnect", role: .destructive) { ble.disconnect() }
                    } else {
                        Button("Scan for X4 Pro") { ble.startScan() }
                    }
                    if let err = ble.lastError {
                        Text(err).font(.footnote).foregroundStyle(.red)
                    }
                }
                Section("About") {
                    Text("Bluecarrel Companion for Xteink X4 Pro (Security v2 BLE, OPDS, Calibre-Web Automated, Readium LCP).")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Reader")
        }
    }
}

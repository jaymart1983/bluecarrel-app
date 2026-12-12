import SwiftUI

@main
struct BluecarrelApp: App {
    @StateObject private var bleManager = ReaderBleManager()
    @StateObject private var catalogStore = OpdsCatalogStore()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(bleManager)
                .environmentObject(catalogStore)
                .onOpenURL { url in
                    handleIncomingURL(url)
                }
        }
    }

    private func handleIncomingURL(_ url: URL) {
        if url.scheme == "opds" || url.scheme == "bluecarrel" {
            catalogStore.handleOAuthCallback(url)
        } else if url.isFileURL {
            catalogStore.importLocalFile(url)
        }
    }
}

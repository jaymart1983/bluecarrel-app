import Combine
import Foundation

struct OpdsSource: Identifiable, Hashable {
    let id: String
    let name: String
    let url: String
    let supportsLcp: Bool
}

struct OpdsBookItem: Identifiable {
    let id: String
    let title: String
    let author: String
    let downloadUrl: String?
    let isLcp: Bool
}

@MainActor
final class OpdsCatalogStore: ObservableObject {
    static let presets: [OpdsSource] = [
        OpdsSource(id: "standard-ebooks", name: "Standard Ebooks", url: "https://standardebooks.org/feeds/opds", supportsLcp: false),
        OpdsSource(id: "ebooks-com", name: "eBooks.com Bookshelf (OPDS + LCP)", url: "https://gateway.ebooks.com/library/v1/library", supportsLcp: true),
        OpdsSource(id: "readino", name: "Readino (OPDS 2.0 + LCP)", url: "https://readino.com/api/v2/opds2", supportsLcp: true),
    ]

    @Published var sources: [OpdsSource] = presets
    @Published var books: [OpdsBookItem] = []
    @Published var importedFiles: [String] = []
    @Published var statusMessage: String?
    @Published var isLoading = false

    func handleOAuthCallback(_ url: URL) {
        statusMessage = "Received OPDS OAuth callback (\(url.scheme ?? "oauth"))"
    }

    func importLocalFile(_ url: URL) {
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        let name = url.lastPathComponent
        if !importedFiles.contains(name) {
            importedFiles.insert(name, at: 0)
        }
        statusMessage = "Imported \(name)"
    }

    func fetchOpds2(_ source: OpdsSource) async {
        guard let url = URL(string: source.url), url.scheme == "https" else {
            statusMessage = "Catalog URL must use https://"
            return
        }
        isLoading = true
        statusMessage = nil
        defer { isLoading = false }
        do {
            var req = URLRequest(url: url)
            req.setValue("application/opds+json, application/opds-authentication+json", forHTTPHeaderField: "Accept")
            let (data, resp) = try await URLSession.shared.data(for: req)
            if let http = resp as? HTTPURLResponse, http.statusCode == 401 {
                statusMessage = "Sign-in required for \(source.name) (OPDS Authentication)"
                return
            }
            if let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
               let pubs = root["publications"] as? [[String: Any]] {
                books = pubs.compactMap { pub in
                    guard let meta = pub["metadata"] as? [String: Any],
                          let title = meta["title"] as? String else { return nil }
                    let author = (meta["author"] as? String)
                        ?? ((meta["author"] as? [String: Any])?["name"] as? String)
                        ?? "Unknown"
                    let id = (meta["identifier"] as? String) ?? title
                    return OpdsBookItem(id: id, title: title, author: author, downloadUrl: nil, isLcp: source.supportsLcp)
                }
            }
        } catch {
            statusMessage = error.localizedDescription
        }
    }
}

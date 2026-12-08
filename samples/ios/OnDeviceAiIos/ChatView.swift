import SwiftUI

struct ChatView: View {
    @ObservedObject var chat: ChatModel
    let mode: SampleMode
    @Environment(\.scenePhase) private var scenePhase
    @FocusState private var promptFocused: Bool

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    VStack(alignment: .leading, spacing: 8) {
                        Label(mode.title, systemImage: mode == .apple ? "iphone" : "play.rectangle")
                            .font(.headline)
                            .accessibilityIdentifier("provider-label")
                        Text(mode.detail).font(.subheadline).foregroundStyle(.secondary)
                        Text("Local-only routing · No cloud fallback")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    .padding().frame(maxWidth: .infinity, alignment: .leading)
                    .background(.quaternary, in: RoundedRectangle(cornerRadius: 16))

                    VStack(alignment: .leading, spacing: 8) {
                        Text("Your prompt").font(.headline)
                        TextEditor(text: $chat.prompt)
                            .frame(minHeight: 100, maxHeight: 160)
                            .padding(8)
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(.secondary.opacity(0.4)))
                            .focused($promptFocused)
                            .disabled(chat.isRunning)
                            .accessibilityLabel("Your prompt")
                            .accessibilityIdentifier("prompt-input")
                        Text("\(chat.prompt.count) / 2,000 characters")
                            .font(.caption).foregroundStyle(chat.prompt.count > 2_000 ? .red : .secondary)
                        HStack {
                            Button {
                                promptFocused = false
                                chat.send()
                            } label: { Label("Send", systemImage: "arrow.up") }
                            .buttonStyle(.borderedProminent)
                            .disabled(!chat.canSend)
                            .accessibilityIdentifier("send-button")
                            Button("Stop") { chat.stop() }
                                .buttonStyle(.bordered)
                                .disabled(!chat.isRunning || chat.status == "Stopping…")
                                .accessibilityIdentifier("stop-button")
                            Spacer()
                            if chat.isRunning { ProgressView().accessibilityLabel("Generating") }
                        }
                    }

                    VStack(alignment: .leading, spacing: 10) {
                        HStack {
                            Text("Response").font(.headline)
                            Spacer()
                            Text(chat.status).font(.caption).foregroundStyle(.secondary)
                                .accessibilityIdentifier("generation-status")
                        }
                        if let notice = chat.notice {
                            Text(notice).font(.subheadline).foregroundStyle(.secondary)
                                .accessibilityIdentifier("request-notice")
                        }
                        Text(chat.response.isEmpty ? "Your response will appear here." : chat.response)
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .accessibilityIdentifier("response-text")
                    }
                    .padding().frame(maxWidth: .infinity, alignment: .leading)
                    .background(.quaternary, in: RoundedRectangle(cornerRadius: 16))

                    Text("Responses may be inaccurate. This example keeps no chat history.")
                        .font(.caption).foregroundStyle(.secondary)
                }
                .padding()
                .frame(maxWidth: 680)
                .frame(maxWidth: .infinity)
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("OnDevice AI")
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if promptFocused {
                    HStack {
                        Spacer()
                        Button("Done") { promptFocused = false }.accessibilityIdentifier("keyboard-done")
                    }
                    .padding(.horizontal)
                    .padding(.vertical, 8)
                    .background(.regularMaterial)
                }
            }
        }
        .onChange(of: scenePhase) { _, phase in if phase != .active { chat.stop() } }
        .onDisappear { chat.stop() }
    }
}

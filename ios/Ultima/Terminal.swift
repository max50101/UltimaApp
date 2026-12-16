import SwiftUI

struct Terminal: View {
    @Environment(Demo.self) private var demo
    let session: Session
    @FocusState private var focused: Bool
    @State private var control = false
    @State private var key = ""
    private var writable: Bool { session.stream == .shell }

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Text("● " + session.computer.name).foregroundStyle(.mint)
                Spacer()
                Text(writable ? "Demo · Input enabled" : "Demo · View only")
            }.font(.footnote)
            ScrollViewReader { reader in
                ScrollView {
                    VStack(alignment: .leading, spacing: 8) {
                        if writable {
                            Text("maks@\(session.computer.name.lowercased().replacingOccurrences(of: " ", with: "-")) ~/UltimaApp")
                                .foregroundStyle(.mint)
                            Text("$ git status -sb")
                            Text("## main...origin/main").foregroundStyle(.cyan)
                            Text("$ ./gradlew build").padding(.top)
                            Text("› Task :shared:domain:build\n› Task :shared:ui:jvmTest").foregroundStyle(.secondary)
                            Text("BUILD SUCCESSFUL in 22s").foregroundStyle(.mint)
                            Text("$ codex").padding(.top)
                            Text("Codex  /  UltimaApp · main").foregroundStyle(.cyan)
                            Text("› Check the pairing flow")
                            ForEach(Array((demo.history[session] ?? []).enumerated()), id: \.offset) { _, line in
                                Text("$ " + line)
                            }
                        } else {
                            Text("09:40:51 INFO Relay online\n09:41:06 INFO iPhone connected")
                        }
                    }
                    .font(.subheadline.monospaced()).lineSpacing(6)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    Color.clear.frame(height: 1).id("end")
                }
                .onChange(of: demo.history[session]?.count) {
                    reader.scrollTo("end", anchor: .bottom)
                }
                .onChange(of: focused) {
                    if focused { reader.scrollTo("end", anchor: .bottom) }
                }
            }
            if writable {
                if !key.isEmpty { Text("Simulated key · " + key).font(.caption).foregroundStyle(.mint) }
                HStack {
                    Text("›").foregroundStyle(.mint)
                    TextField("Demo input", text: Binding(
                        get: { demo.drafts[session] ?? "" },
                        set: { value in
                            if control, let last = value.last {
                                key = "Ctrl + " + String(last)
                                control = false
                            } else {
                                demo.drafts[session] = value
                                key = ""
                            }
                        }))
                        .focused($focused).textInputAutocapitalization(.never).autocorrectionDisabled()
                        .onSubmit { demo.send(session) }
                    Button { demo.send(session) } label: {
                        Image(systemName: "arrow.up.circle.fill").font(.title)
                    }.accessibilityLabel("Send demo input")
                }.padding(10).background(.white.opacity(0.09), in: .rect(cornerRadius: 12))
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 5) {
                        ForEach(["Esc", "Ctrl", "Tab", "←", "↑", "↓", "→"], id: \.self) { name in
                            Button {
                                let chord = control && name != "Ctrl"
                                control = name == "Ctrl" && !control
                                key = chord ? "Ctrl + " + name : name
                                focused = true
                            } label: {
                                Text(name).font(.callout.monospaced())
                                    .frame(minWidth: 44, minHeight: 44)
                                    .background(control && name == "Ctrl" ? Color.blue : .white.opacity(0.12),
                                                in: .rect(cornerRadius: 9))
                            }
                        }
                    }
                }.fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.horizontal).padding(.bottom, 6)
        .foregroundStyle(.white).tint(.mint)
        .background(Color(red: 0.045, green: 0.07, blue: 0.12).ignoresSafeArea())
        .navigationTitle(session.stream.rawValue).navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(.visible, for: .navigationBar)
        .toolbarColorScheme(.dark, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        .environment(\.colorScheme, .dark)
    }
}

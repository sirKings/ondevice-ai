import ConsumerCore
import Dispatch
import Darwin

@main
enum ConsumerMain {
    static func main() async {
        guard CommandLine.arguments.count == 2 else {
            fputs("Pass the copied authored tokens.onnx path.\n", stderr)
            exit(2)
        }
        let modelPath = CommandLine.arguments[1]
        let code: Int32 = await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let result = IosConsumerKt.runAcceptance(modelPath: modelPath)
                print(result)
                fflush(stdout)
                continuation.resume(returning: result == "KMP_IOS_NATIVE_CONSUMER_PASS" ? 0 : 1)
            }
        }
        exit(code)
    }
}

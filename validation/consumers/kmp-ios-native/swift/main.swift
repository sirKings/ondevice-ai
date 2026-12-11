import ConsumerCore
import Darwin

@main
enum ConsumerMain {
    static func main() {
        guard CommandLine.arguments.count == 2 else {
            fputs("Pass the copied authored tokens.onnx path.\n", stderr)
            exit(2)
        }
        let result = IosConsumerKt.runAcceptance(modelPath: CommandLine.arguments[1])
        print(result)
        if result != "KMP_IOS_NATIVE_CONSUMER_PASS" { exit(1) }
    }
}

import ConsumerCore
import Darwin

@main
enum ConsumerMain {
    static func main() {
        guard CommandLine.arguments.count == 3 else {
            fputs("Pass the authored tokens.onnx path and separately installed pinned Qwen model path.\n", stderr)
            exit(2)
        }
        let baseline = IosConsumerKt.runAcceptance(modelPath: CommandLine.arguments[1])
        print(baseline)
        fflush(stdout)
        if baseline != "KMP_IOS_NATIVE_CONSUMER_PASS" { exit(1) }
        let result = TrainedLiteRtConsumerKt.runTrainedLiteRtAcceptance(
            onnxModelPath: CommandLine.arguments[1],
            textModelPath: CommandLine.arguments[2]
        )
        print(result)
        fflush(stdout)
        if result != "KMP_IOS_TRAINED_LITERT_ONNX_PASS" { exit(1) }
    }
}

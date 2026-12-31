package tech.mmarca.healthcalculations.insights

import java.nio.ByteBuffer
import java.util.Base64
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.tanh

/**
 * A small network that reads a whole night, minute after minute, once from its beginning and once from its
 * end, so what it says of a minute rests on all of them: a dense layer, layers of gated recurrent units
 * (GRU: Cho and colleagues 2014, doi:10.3115/v1/D14-1179) in both directions, and a dense layer with a
 * score a class. The equations are PyTorch's, which trained it.
 *
 * Plain arithmetic on the phone: a night takes some tens of millions of multiplications. Deterministic.
 */
internal class SleepNetwork private constructor(private val first: Dense, private val layers: List<Pair<Gru, Gru>>, private val last: Dense) {

    /** A row of scores for each row of [night], by class. */
    fun scores(night: List<FloatArray>): List<FloatArray> {
        var rows = night.map { row -> first.of(row).also { for (i in it.indices) it[i] = max(it[i], 0f) } }
        for ((forward, backward) in layers) {
            val ahead = forward.over(rows)
            val back = backward.over(rows.asReversed()).asReversed()
            rows = List(rows.size) { ahead[it] + back[it] }
        }
        return rows.map(last::of)
    }

    private class Dense(private val weights: Matrix, private val bias: FloatArray) {
        fun of(input: FloatArray): FloatArray = weights.times(input).also { for (i in it.indices) it[i] += bias[i] }
    }

    /** One direction of a layer. Its matrices hold the reset gate's rows, the update gate's and the new state's, in turn. */
    private class Gru(private val fromInput: Matrix, private val fromState: Matrix, private val inputBias: FloatArray, private val stateBias: FloatArray) {
        fun over(rows: List<FloatArray>): List<FloatArray> {
            val size = fromState.columns
            var state = FloatArray(size)
            return rows.map { row ->
                val x = fromInput.times(row)
                val h = fromState.times(state)
                val before = state
                state = FloatArray(size) { i ->
                    val reset = sigmoid(x[i] + inputBias[i] + h[i] + stateBias[i])
                    val u = size + i
                    val update = sigmoid(x[u] + inputBias[u] + h[u] + stateBias[u])
                    val n = 2 * size + i
                    val fresh = tanh(x[n] + inputBias[n] + reset * (h[n] + stateBias[n]))
                    (1f - update) * fresh + update * before[i]
                }
                state
            }
        }

        private fun sigmoid(x: Float) = 1f / (1f + exp(-x))
    }

    private class Matrix(val columns: Int, private val values: FloatArray) {
        fun times(vector: FloatArray): FloatArray {
            require(vector.size == columns) { "a row of $columns, not ${vector.size}" }
            return FloatArray(values.size / columns) { row ->
                var sum = 0f
                val at = row * columns
                for (i in 0 until columns) sum += values[at + i] * vector[i]
                sum
            }
        }
    }

    companion object {
        private const val GATES = 3
        private const val DIRECTIONS = 2

        /**
         * The sizes (inputs, units, layers, classes, a byte each), then the matrices in the order they are used.
         * A row of a matrix is its step (f32) and a signed byte a weight, a bias an f32.
         */
        fun decode(data: String): SleepNetwork {
            val buffer = ByteBuffer.wrap(Base64.getDecoder().decode(data))
            val (inputs, units, layers, classes) = List(4) { buffer.get().toInt() and 0xFF }
            fun matrix(rows: Int, columns: Int): Matrix {
                val values = FloatArray(rows * columns)
                for (row in 0 until rows) {
                    val step = buffer.float
                    for (column in 0 until columns) values[row * columns + column] = buffer.get() * step
                }
                return Matrix(columns, values)
            }
            fun floats(size: Int) = FloatArray(size) { buffer.float }
            fun dense(rows: Int, columns: Int) = Dense(matrix(rows, columns), floats(rows))
            fun gru(columns: Int) =
                Gru(matrix(GATES * units, columns), matrix(GATES * units, units), floats(GATES * units), floats(GATES * units))
            val first = dense(units, inputs)
            val between = List(layers) { layer ->
                val columns = if (layer == 0) units else DIRECTIONS * units
                gru(columns) to gru(columns)
            }
            return SleepNetwork(first, between, dense(classes, DIRECTIONS * units)).also { check(!buffer.hasRemaining()) { "more than the network" } }
        }
    }
}

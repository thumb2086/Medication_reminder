package com.example.medicationreminderapp

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.example.medicationreminderapp.databinding.FragmentFirmwareUpdateBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

class FirmwareUpdateFragment : Fragment(), BluetoothLeManager.BleListener {

    private var _binding: FragmentFirmwareUpdateBinding? = null
    private val binding get() = _binding!!

    private var selectedFirmwareUri: Uri? = null

    private val bluetoothLeManager: BluetoothLeManager? by lazy {
        (activity as? MainActivity)?.bluetoothLeManager
    }

    private val selectFirmwareLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                selectedFirmwareUri = uri
                binding.firmwareFileName.text = uri.lastPathSegment
                binding.startUpdateButton.isEnabled = true
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentFirmwareUpdateBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bluetoothLeManager?.addListener(this)

        binding.selectFirmwareButton.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "application/octet-stream"
                addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            selectFirmwareLauncher.launch(intent)
        }

        binding.startUpdateButton.setOnClickListener {
            val uri = selectedFirmwareUri ?: return@setOnClickListener
            val manager = bluetoothLeManager
            if (manager?.isConnected() != true) {
                Toast.makeText(requireContext(), R.string.connect_box_first, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.startUpdateButton.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val firmwareBytes = withContext(Dispatchers.IO) {
                        requireContext().contentResolver.openInputStream(uri)?.use(::readBoundedFirmware)
                    }
                    if (firmwareBytes == null || firmwareBytes.size > MAX_FIRMWARE_SIZE) {
                        binding.startUpdateButton.isEnabled = true
                        Toast.makeText(requireContext(), R.string.firmware_file_invalid, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    manager.startOtaUpdate(firmwareBytes)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (_: Exception) {
                    if (_binding == null) return@launch
                    binding.startUpdateButton.isEnabled = true
                    Toast.makeText(requireContext(), R.string.firmware_file_invalid, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        bluetoothLeManager?.removeListener(this)
        _binding = null
    }

    override fun onStatusUpdate(messageResId: Int, vararg formatArgs: Any) {
        if (_binding != null && messageResId == R.string.ble_status_write_failed) {
            binding.startUpdateButton.isEnabled = true
            Toast.makeText(requireContext(), R.string.firmware_update_failed, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDeviceConnected() {}

    override fun onDeviceDisconnected() {
        if (_binding != null) binding.startUpdateButton.isEnabled = true
    }

    override fun onReconnectStarted() {}

    override fun onReconnectFailed() {}

    override fun onProtocolVersionReported(version: Int) {}

    override fun onMedicationTaken(slotNumber: Int) {}

    override fun onBoxStatusUpdate(slotMask: Byte) {}

    override fun onTimeSyncAcknowledged() {}

    override fun onEngineeringModeUpdate(isEngineeringMode: Boolean) {}

    override fun onSensorData(temperature: Float, humidity: Float) {}

    override fun onHistoricSensorData(timestamp: Long, temperature: Float, humidity: Float) {}

    override fun onHistoricDataComplete() {}

    override fun onWifiStatusUpdate(status: Int) {}

    override fun onError(errorCode: Int) {}

    private fun readBoundedFirmware(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_FIRMWARE_SIZE) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    override fun onOtaProgressUpdate(progress: Int) {
        if (_binding == null) return
        binding.updateProgressBar.progress = progress
        if (progress >= 100) binding.startUpdateButton.isEnabled = true
    }

    companion object {
        private const val MAX_FIRMWARE_SIZE = 8 * 1024 * 1024
    }
}

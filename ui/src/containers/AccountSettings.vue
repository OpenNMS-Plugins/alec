<script setup lang="ts">
import { FeatherRadioGroup, FeatherRadio } from '@featherds/radio'
import SituationListBtn from '@/elements/SituationListBtn.vue'
import { FeatherCheckbox } from '@featherds/checkbox'
import { FeatherInput } from '@featherds/input'
import { FeatherTextarea } from '@featherds/textarea'
import MarkComplete from '@featherds/icon/action/MarkComplete'
import Help from '@featherds/icon/action/Help'
import Restore from '@featherds/icon/action/Restore'
import ExpandMore from '@featherds/icon/navigation/ExpandMore'
import { FeatherIcon } from '@featherds/icon'
import CONST from '@/helpers/constants'
import { useUserStore } from '@/store/useUserStore'
import { computed, markRaw, onMounted, onUnmounted, ref } from 'vue'
import { FeatherButton } from '@featherds/button'
import { FeatherSnackbar } from '@featherds/snackbar'
import {
	FeatherTab,
	FeatherTabContainer,
	FeatherTabPanel
} from '@featherds/tabs'
import {
	closeAllOpenSituations,
	getLastEngineError,
	getLastLlmConfigError,
	reEvaluateAllOpenAlarms,
	validateLLMConfig
} from '@/services/AlecService'
import { TLLMConfigRequest, TLLMValidationResult } from '@/types/TUser'
import {
	endpointSuggestions,
	modelSuggestionsForUrl,
	providerForUrl
} from '@/helpers/llmSuggestions'

// Humanize a token count for display: 1234567 -> "1.2M", 4800 -> "4.8K".
// Raw count goes into the title attribute for hover.
const humanizeTokens = (n: number): string => {
	if (n >= 1_000_000) return (n / 1_000_000).toFixed(1) + 'M'
	if (n >= 1_000) return (n / 1_000).toFixed(1) + 'K'
	return String(n)
}

// Dollar-value estimation is intentionally disabled for now — the cost model is
// being reworked separately. Keep this helper (and its callsite, commented out
// in the template) so it can be restored once the new estimation lands.
// const formatUsd = (n: number): string => {
// 	if (n < 0.01) return '~$0.00'
// 	return '~$' + n.toFixed(2)
// }

const Icons = markRaw({
	MarkComplete,
	Help,
	Restore,
	ExpandMore
})

const ENGINE_DEFAULTS = {
	alpha: 145,
	beta: 0.55,
	epsilon: 150,
	hellingerW: 4851.28,
	hellingerBias: -1986.00
}

const userStore = useUserStore()
const engineName = ref(userStore.engineInfo?.engineName || CONST.ENGINE_DBSCAN)
// Hellinger is the system default on a fresh install (no saved config).
// If a saved config exists, honour what's persisted.
const hellinger = ref(
	userStore.engineInfo
		? userStore.engineInfo.distanceMeasureName === CONST.HELLINGER_OPTION
		: true
)
const alpha = ref(userStore.engineInfo?.alpha ?? ENGINE_DEFAULTS.alpha)
const beta = ref(userStore.engineInfo?.beta ?? ENGINE_DEFAULTS.beta)
const epsilon = ref(userStore.engineInfo?.epsilon ?? ENGINE_DEFAULTS.epsilon)
const hellingerW = ref(
	userStore.engineInfo?.hellingerW ?? ENGINE_DEFAULTS.hellingerW
)
const hellingerBias = ref(
	userStore.engineInfo?.hellingerBias ?? ENGINE_DEFAULTS.hellingerBias
)

const isClustering = computed(() => engineName.value === CONST.ENGINE_DBSCAN)
const showHellingerVars = computed(() => isClustering.value && hellinger.value)

// --- LLM-based clustering engine (ALEC-301) ---
const isLlmEngine = computed(() => engineName.value === CONST.ENGINE_LLM)
// Whether the LLM setup is usable by the engine: see llmValidated below.
// How often ALEC asks the LLM to re-cluster. Stored in ms; entered in seconds.
// The range mirrors the server's (LlmEngineFactory).
const CLUSTER_INTERVAL = { default: 300, min: 30, max: 86400 }
const clusterIntervalSeconds = ref<number | string>(
	userStore.engineInfo?.clusterFrequencyMs
		? Math.round(userStore.engineInfo.clusterFrequencyMs / 1000)
		: CLUSTER_INTERVAL.default
)
// How long ALEC waits for one clustering answer, and how many alarms go into
// one request. The ranges mirror the server's (LlmEngineFactory), which
// rejects anything outside them.
const CLUSTER_REQUEST_TIMEOUT = { default: 120, min: 10, max: 900 }
const CLUSTER_MAX_ALARMS = { default: 200, min: 10, max: 1000 }
// 0 sends no max_tokens, leaving the model's own output limit in charge.
const CLUSTER_MAX_OUTPUT_TOKENS = { default: 0, min: 256, max: 200000 }
const clusterRequestTimeoutSeconds = ref<number | string>(
	userStore.engineInfo?.requestTimeoutSeconds ?? CLUSTER_REQUEST_TIMEOUT.default
)
const clusterMaxAlarmsPerRequest = ref<number | string>(
	userStore.engineInfo?.maxAlarmsPerRequest ?? CLUSTER_MAX_ALARMS.default
)
const clusterMaxOutputTokens = ref<number | string>(
	userStore.engineInfo?.maxOutputTokens ?? CLUSTER_MAX_OUTPUT_TOKENS.default
)
const wholeNumberRangeError = (
	value: number | string,
	range: { min: number; max: number }
) => {
	const n = Number(value)
	const valid =
		String(value).trim() !== '' &&
		Number.isInteger(n) &&
		n >= range.min &&
		n <= range.max
	return valid
		? undefined
		: `Enter a whole number between ${range.min} and ${range.max}.`
}
const clusterRequestTimeoutError = computed(() =>
	wholeNumberRangeError(clusterRequestTimeoutSeconds.value, CLUSTER_REQUEST_TIMEOUT)
)
const clusterIntervalError = computed(() =>
	wholeNumberRangeError(clusterIntervalSeconds.value, CLUSTER_INTERVAL)
)
const clusterMaxAlarmsError = computed(() =>
	wholeNumberRangeError(clusterMaxAlarmsPerRequest.value, CLUSTER_MAX_ALARMS)
)
const maxOutputTokensError = (value: number | string) => {
	if (String(value).trim() !== '' && Number(value) === 0) {
		return undefined
	}
	return wholeNumberRangeError(value, CLUSTER_MAX_OUTPUT_TOKENS)
		? `Enter 0 for no limit, or a whole number between ${CLUSTER_MAX_OUTPUT_TOKENS.min} and ${CLUSTER_MAX_OUTPUT_TOKENS.max}.`
		: undefined
}
const clusterMaxOutputTokensError = computed(() =>
	maxOutputTokensError(clusterMaxOutputTokens.value)
)
// Root cause analysis has the same two request limits, with the same ranges
// (mirroring LlmConfigImpl on the server).
const rcaRequestTimeoutSeconds = ref<number | string>(
	userStore.llmConfig?.rcaRequestTimeoutSeconds ?? CLUSTER_REQUEST_TIMEOUT.default
)
const rcaMaxOutputTokens = ref<number | string>(
	userStore.llmConfig?.rcaMaxOutputTokens ?? CLUSTER_MAX_OUTPUT_TOKENS.default
)
const rcaRequestTimeoutError = computed(() =>
	wholeNumberRangeError(rcaRequestTimeoutSeconds.value, CLUSTER_REQUEST_TIMEOUT)
)
const rcaMaxOutputTokensError = computed(() =>
	maxOutputTokensError(rcaMaxOutputTokens.value)
)
// How long "Validate key" waits for the model's answer. Sent with the probe
// (so a new value is tested before it is saved) and stored with the LLM config.
const VALIDATION_TIMEOUT_DEFAULT = 30
const llmValidationTimeoutSeconds = ref<number | string>(
	userStore.llmConfig?.validationTimeoutSeconds ?? VALIDATION_TIMEOUT_DEFAULT
)
const llmValidationTimeoutError = computed(() =>
	wholeNumberRangeError(llmValidationTimeoutSeconds.value, CLUSTER_REQUEST_TIMEOUT)
)
// Default clustering prompt. The operator can edit it (mirrors the RCA system
// prompt). Keep in sync with the engine's built-in default (ALEC-301 phase 3b).
// The default clustering prompt is served by the server (llmConfig
// .defaultClusterPrompt = the engine's built-in constant), exactly like the RCA
// defaultSystemPrompt — the UI never hardcodes it, so the UI and engine defaults
// cannot drift. Blank until the config loads; onMounted hydrates it, and a blank
// clusterPrompt on save makes the engine fall back to its own default anyway.
const llmDefaultClusterPrompt = ref(userStore.llmConfig?.defaultClusterPrompt ?? '')
const clusterPrompt = ref(
	userStore.engineInfo?.clusterPrompt || llmDefaultClusterPrompt.value
)
const clusterPromptIsCustom = computed(
	() =>
		!!llmDefaultClusterPrompt.value &&
		clusterPrompt.value.trim() !== llmDefaultClusterPrompt.value.trim()
)
const resetClusterPromptToDefault = () => {
	clusterPrompt.value = llmDefaultClusterPrompt.value
}

// LLM integration (ALEC-299). API key is write-only from the UI; the
// server returns only `apiKeyPresent` so a stored key is never echoed back.
//
// llmConfigLoaded guards the save: until the stored config has actually been
// fetched into the form, saving unrelated (engine) settings must NOT post the
// LLM section — the blank initial form values would overwrite the stored
// endpoint/model/prompt.
const llmConfigLoaded = ref(userStore.llmConfig !== null)
const llmEnabled = ref(userStore.llmConfig?.enabled ?? false)
// Auto-evaluate default true matches server-side (preserves existing automatic
// behavior). When false, new situations get no LLM call until the user clicks
// Re-evaluate on the AI Suggestions tab.
const llmAutoEvaluate = ref(userStore.llmConfig?.autoEvaluate ?? true)
// OpenAI-compatible endpoint + model. ALEC ships with NO default: both start
// blank and the operator chooses a provider/model (the comboboxes below offer
// curated suggestions but don't pre-fill). Each field also carries an
// operator-recorded "default" (set via "Set as default") used by "Reset to
// default" — both blank until recorded.
const llmBaseUrl = ref(userStore.llmConfig?.baseUrl ?? '')
const llmModel = ref(userStore.llmConfig?.model ?? '')
const llmDefaultBaseUrl = ref(userStore.llmConfig?.defaultBaseUrl ?? '')
const llmDefaultModel = ref(userStore.llmConfig?.defaultModel ?? '')
// Shared "LLM Setup" token budgets (0 = unlimited). Stored as numbers; the
// number inputs bind to these.
const llmDailyTokenLimit = ref(userStore.llmConfig?.dailyTokenLimit ?? 0)
const llmMonthlyTokenLimit = ref(userStore.llmConfig?.monthlyTokenLimit ?? 0)
// The system prompt is editable. The server hands us both the effective prompt
// (stored or default) and the canonical default — we hold the default so the
// Reset button doesn't need the long text hard-coded here. Until the config
// loads we fall back to empty strings; onMounted hydrates both.
const llmSystemPrompt = ref(userStore.llmConfig?.systemPrompt ?? '')
const llmDefaultSystemPrompt = ref(userStore.llmConfig?.defaultSystemPrompt ?? '')
// True once we know the default and the textarea has been edited away from it —
// drives the enabled state of the Reset button.
const llmSystemPromptIsCustom = computed(
	() =>
		llmDefaultSystemPrompt.value.length > 0 &&
		llmSystemPrompt.value.trim() !== llmDefaultSystemPrompt.value.trim()
)
const resetSystemPromptToDefault = () => {
	llmSystemPrompt.value = llmDefaultSystemPrompt.value
}

// --- Endpoint / Model: reset-to-default + set-as-default ---
// "Reset to default" restores the recorded default; enabled only once a default
// exists and the field has drifted from it. "Set as default" records the current
// value as that field's default; enabled when the field is non-blank and differs
// from the recorded default. Both persist on Save.
const canResetBaseUrl = computed(
	() =>
		llmDefaultBaseUrl.value.trim().length > 0 &&
		llmBaseUrl.value.trim() !== llmDefaultBaseUrl.value.trim()
)
const canResetModel = computed(
	() =>
		llmDefaultModel.value.trim().length > 0 &&
		llmModel.value.trim() !== llmDefaultModel.value.trim()
)
const canSetBaseUrlDefault = computed(
	() =>
		llmBaseUrl.value.trim().length > 0 &&
		llmBaseUrl.value.trim() !== llmDefaultBaseUrl.value.trim()
)
const canSetModelDefault = computed(
	() =>
		llmModel.value.trim().length > 0 &&
		llmModel.value.trim() !== llmDefaultModel.value.trim()
)
const resetBaseUrlToDefault = () => {
	llmBaseUrl.value = llmDefaultBaseUrl.value
}
const resetModelToDefault = () => {
	llmModel.value = llmDefaultModel.value
}
const setBaseUrlDefault = () => {
	llmDefaultBaseUrl.value = llmBaseUrl.value.trim()
}
const setModelDefault = () => {
	llmDefaultModel.value = llmModel.value.trim()
}

// --- Endpoint / Model suggestion comboboxes ---
// The fields stay free-text (type any URL/model — essential for local servers);
// these dropdowns just offer curated suggestions. Model suggestions are
// contextual to the entered endpoint. See helpers/llmSuggestions.ts.
const endpointOptions = endpointSuggestions()
const showEndpointMenu = ref(false)
const showModelMenu = ref(false)
const modelOptions = computed(() => modelSuggestionsForUrl(llmBaseUrl.value))
const matchedProvider = computed(() => providerForUrl(llmBaseUrl.value))
const pickEndpoint = (url: string) => {
	llmBaseUrl.value = url
	showEndpointMenu.value = false
}
const pickModel = (id: string) => {
	llmModel.value = id
	showModelMenu.value = false
}
// Close any open suggestion menu when clicking outside the combobox.
const closeMenusOnOutside = (e: MouseEvent) => {
	const target = e.target as HTMLElement | null
	if (!target || !target.closest('.llm-combo')) {
		showEndpointMenu.value = false
		showModelMenu.value = false
	}
}
const llmApiKey = ref('')
const llmApiKeyPresent = ref(userStore.llmConfig?.apiKeyPresent ?? false)
const llmApiKeyCleared = ref(false)

// Validate (test) the endpoint/model/key without saving.
const llmValidating = ref(false)
const llmValidationResult = ref<TLLMValidationResult | null>(null)

// True when there's no key the server could test — none typed and none stored.
const llmCannotValidate = computed(
	() =>
		llmApiKey.value.trim().length === 0 &&
		(!llmApiKeyPresent.value || llmApiKeyCleared.value)
)

const validateLlm = async () => {
	if (llmValidationTimeoutError.value) return
	llmValidationResult.value = null
	llmSetupCheckedFingerprint.value = null
	llmValidating.value = true
	const fingerprint = llmSetupFingerprint.value
	try {
		// Send the current form values. Send the typed key if present; otherwise
		// omit it so the server validates the already-stored key.
		const req: TLLMConfigRequest = {
			enabled: llmEnabled.value,
			autoEvaluate: llmAutoEvaluate.value,
			baseUrl: llmBaseUrl.value.trim(),
			model: llmModel.value.trim(),
			validationTimeoutSeconds: Number(llmValidationTimeoutSeconds.value)
		}
		const typedKey = llmApiKey.value.trim()
		if (typedKey.length > 0) {
			req.apiKey = typedKey
		}
		llmValidationResult.value = await validateLLMConfig(req)
		llmSetupCheckedFingerprint.value = fingerprint
	} finally {
		llmValidating.value = false
	}
}

// --- Validated LLM setup (ALEC-310) ---
// Both LLM features (Root Cause Analysis, LLM-based clustering) require a
// VALIDATED setup: the endpoint/model/key must have passed "Validate key".
// Two sources count:
//  * the stored setup, when the server reports it validated (the server keeps
//    the record of the last successful probe — the UI cannot claim it) and the
//    form still matches what is stored;
//  * a probe run from this form, for exactly the values currently in it.
// The fingerprint covers the fields the probe depends on, so editing any of
// them invalidates a result until the probe is run again.
const llmSetupFingerprint = computed(() =>
	JSON.stringify([
		llmBaseUrl.value.trim(),
		llmModel.value.trim(),
		llmApiKey.value.trim(),
		llmApiKeyCleared.value
	])
)
const llmSetupCheckedFingerprint = ref<string | null>(null)
const llmProbeValidated = computed(
	() =>
		llmValidationResult.value?.ok === true &&
		llmSetupCheckedFingerprint.value === llmSetupFingerprint.value
)
// A displayed validation result that no longer matches the form (a field was
// edited after it ran).
const llmValidationStale = computed(
	() =>
		llmValidationResult.value !== null &&
		llmSetupCheckedFingerprint.value !== llmSetupFingerprint.value
)
// True when the endpoint, model or key in the form differ from what is stored.
const llmSetupDirty = computed(() => {
	const stored = userStore.llmConfig
	// Nothing loaded (the fetch is in flight, or failed) means nothing to
	// compare against — and Save does not post the LLM section then. Counting
	// it as an edit would lock the other tabs with no way out.
	if (!stored) return false
	return (
		llmBaseUrl.value.trim() !== (stored.baseUrl ?? '') ||
		llmModel.value.trim() !== (stored.model ?? '') ||
		llmApiKey.value.trim().length > 0 ||
		llmApiKeyCleared.value
	)
})
const llmStoredValidated = computed(() => userStore.llmConfig?.validated === true)
const llmValidated = computed(
	() =>
		llmProbeValidated.value ||
		(!llmSetupDirty.value && llmStoredValidated.value)
)
// The Enable checkbox (and the LLM Based engine radio) gray out on this until
// the setup is validated; it also drives their "requires a validated LLM" hints.
const llmCannotEnable = computed(() => !llmValidated.value)
// An edited setup that has not been validated locks the user on the LLM Setup
// tab (the other tabs are disabled) and blocks Save, until it is validated or
// discarded. Clearing the key is exempt: there is nothing to validate and the
// integration turns off on save.
const llmSetupLocked = computed(
	() =>
		llmSetupDirty.value && !llmApiKeyCleared.value && !llmValidated.value
)
// "Go back to where I was": restore the stored endpoint/model/key state and
// drop the validation result — used after a failed validation or a change of
// mind.
// The engine choice "Remove LLM configuration" replaced, so Discard can put it
// back; null when the engine was not touched.
const engineBeforeRemove = ref<string | null>(null)
const discardLlmSetupChanges = () => {
	const stored = userStore.llmConfig
	llmBaseUrl.value = stored?.baseUrl ?? ''
	llmModel.value = stored?.model ?? ''
	llmDefaultBaseUrl.value = stored?.defaultBaseUrl ?? ''
	llmDefaultModel.value = stored?.defaultModel ?? ''
	llmApiKey.value = ''
	llmApiKeyCleared.value = false
	llmApiKeyPresent.value = stored?.apiKeyPresent ?? false
	// Clear Key / Remove turned the feature off; "back to where I was" turns
	// it on again only if it was stored on (Save re-checks validation anyway).
	llmEnabled.value = stored?.enabled ?? false
	llmValidationTimeoutSeconds.value =
		stored?.validationTimeoutSeconds ?? VALIDATION_TIMEOUT_DEFAULT
	llmValidationResult.value = null
	llmSetupCheckedFingerprint.value = null
	if (engineBeforeRemove.value !== null) {
		engineName.value = engineBeforeRemove.value
		engineBeforeRemove.value = null
	}
}
// Capture-phase guard on the tab strip: while the setup is locked, swallow
// any click on (or keyboard navigation from) the tab list that would leave
// the LLM Setup tab, before Feather's own handlers see it. Clicks inside the
// panels are untouched.
const guardTabSwitch = (evt: Event) => {
	if (!llmSetupLocked.value) return
	const target = evt.target as HTMLElement | null
	if (!target || !target.closest('[role="tablist"]')) return
	if (evt.type === 'keydown') {
		const key = (evt as KeyboardEvent).key
		if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(key)) return
	} else if (target.closest('[data-test="tab-llm-setup"]')) {
		return
	}
	evt.stopPropagation()
	evt.preventDefault()
}
// True while an LLM feature is selected but the setup it needs is not
// validated — on load (the validation record is gone, or an upgrade) or
// because the key is being cleared. The banner tells the user to pick the
// non-LLM options; Save refuses until they do (or validate).
const llmNotValidatedNotice = computed(() => {
	if (llmValidated.value || (!llmEnabled.value && !isLlmEngine.value)) return ''
	const features: string[] = []
	if (llmEnabled.value) features.push('turn LLM Root Cause Analysis off')
	if (isLlmEngine.value) {
		features.push('switch the Correlation Engine to Clustering')
	}
	const choose = `Choose the non-LLM options: ${features.join(' and ')}.`
	if (llmApiKeyCleared.value) {
		return `The API key is being cleared, and the record of its validation with it, so the LLM features can no longer run. ${choose} Then save.`
	}
	return `The LLM configuration is not validated, so the LLM features cannot run. ${choose} Or validate the setup on the LLM Setup tab. Then save.`
})
// "Remove LLM configuration": everything back to the empty state in one step —
// the key (and, server-side, its validation record), endpoint, model, the
// recorded defaults, Root Cause Analysis off and the engine back to
// Clustering. Nothing is persisted until Save.
const llmSetupHasAnything = computed(
	() =>
		(llmApiKeyPresent.value && !llmApiKeyCleared.value) ||
		llmBaseUrl.value.trim().length > 0 ||
		llmModel.value.trim().length > 0 ||
		llmDefaultBaseUrl.value.trim().length > 0 ||
		llmDefaultModel.value.trim().length > 0
)
const removeLlmConfiguration = () => {
	if (
		!window.confirm(
			'Remove the LLM configuration?\n\n' +
				'This clears the API key (and the record of its validation), the endpoint, ' +
				'the model and the recorded defaults, turns LLM Root Cause Analysis off and ' +
				'switches the correlation engine to Clustering. Nothing is stored until you ' +
				'click Save Changes.'
		)
	) {
		return
	}
	llmApiKey.value = ''
	llmApiKeyCleared.value = true
	llmApiKeyPresent.value = false
	llmEnabled.value = false
	llmBaseUrl.value = ''
	llmModel.value = ''
	llmDefaultBaseUrl.value = ''
	llmDefaultModel.value = ''
	llmValidationResult.value = null
	llmSetupCheckedFingerprint.value = null
	if (isLlmEngine.value) {
		engineBeforeRemove.value = engineName.value
		engineName.value = CONST.ENGINE_DBSCAN
	}
}
const LLM_VALIDATE_HINT =
	'Set the endpoint, model and API key on the LLM Setup tab and click Validate key first.'
// The reason a save is blocked by the LLM setup, or '' when it may proceed.
const llmSetupSaveBlockedReason = computed(() => {
	if (isLlmEngine.value && llmApiKeyCleared.value) {
		return 'The API key is being cleared, so LLM-based clustering can no longer run. Switch the Correlation Engine to Clustering before saving.'
	}
	if (isLlmEngine.value && !llmValidated.value) {
		return `LLM-based clustering needs a validated LLM. ${LLM_VALIDATE_HINT}`
	}
	// The LLM section is only posted once the stored config has loaded (see
	// llmConfigLoaded); until then there is nothing else to gate.
	if (!llmConfigLoaded.value) return ''
	if (llmEnabled.value && !llmApiKeyCleared.value && !llmValidated.value) {
		return `LLM Root Cause Analysis needs a validated LLM. ${LLM_VALIDATE_HINT}`
	}
	if (llmSetupLocked.value) {
		return 'The LLM setup changed. Click Validate key on the LLM Setup tab (or discard the changes) before saving.'
	}
	return ''
})

const clearLLMApiKey = () => {
	llmApiKey.value = ''
	llmApiKeyCleared.value = true
	llmApiKeyPresent.value = false
	llmEnabled.value = false
}

const showHelp = ref(false)
const showEngineHelp = ref(false)
const showLLMKeyHelp = ref(false)
const showSetupHelp = ref(false)
const showNotification = ref(false)
const isError = ref(false)
const message = ref('')

const showUsageDetails = ref(false)

onMounted(async () => {
	document.addEventListener('mousedown', closeMenusOnOutside)
	// engineInfo is usually pre-populated by the app shell; the LLM config
	// has no such pre-load, so fetch it here on first render.
	if (userStore.llmConfig === null) {
		const result = await userStore.getLLMConfig()
		if (result) {
			llmConfigLoaded.value = true
			llmEnabled.value = result.enabled
			llmAutoEvaluate.value = result.autoEvaluate
			llmBaseUrl.value = result.baseUrl || ''
			llmModel.value = result.model || ''
			llmDefaultBaseUrl.value = result.defaultBaseUrl || ''
			llmDefaultModel.value = result.defaultModel || ''
			llmDailyTokenLimit.value = result.dailyTokenLimit ?? 0
			llmMonthlyTokenLimit.value = result.monthlyTokenLimit ?? 0
			rcaRequestTimeoutSeconds.value =
				result.rcaRequestTimeoutSeconds ?? CLUSTER_REQUEST_TIMEOUT.default
			rcaMaxOutputTokens.value =
				result.rcaMaxOutputTokens ?? CLUSTER_MAX_OUTPUT_TOKENS.default
			llmValidationTimeoutSeconds.value =
				result.validationTimeoutSeconds ?? VALIDATION_TIMEOUT_DEFAULT
			llmDefaultSystemPrompt.value = result.defaultSystemPrompt || ''
			llmSystemPrompt.value =
				result.systemPrompt || result.defaultSystemPrompt || ''
			// Server-served clustering-prompt default (see llmDefaultClusterPrompt).
			llmDefaultClusterPrompt.value = result.defaultClusterPrompt || ''
			if (!clusterPrompt.value) {
				clusterPrompt.value = llmDefaultClusterPrompt.value
			}
			llmApiKeyPresent.value = result.apiKeyPresent
		}
	}
	// Fetch the usage rollup once on mount; refreshed after every successful save.
	await userStore.getLLMUsage(30)
})

onUnmounted(() => {
	document.removeEventListener('mousedown', closeMenusOnOutside)
})

const resetVariablesToDefaults = () => {
	alpha.value = ENGINE_DEFAULTS.alpha
	beta.value = ENGINE_DEFAULTS.beta
	epsilon.value = ENGINE_DEFAULTS.epsilon
	hellingerW.value = ENGINE_DEFAULTS.hellingerW
	hellingerBias.value = ENGINE_DEFAULTS.hellingerBias
}

const notify = (msg: string, error: boolean) => {
	message.value = msg
	isError.value = error
	showNotification.value = true
}

const buildLLMRequest = (): TLLMConfigRequest => {
	if (llmApiKeyCleared.value) {
		// Clearing wins regardless of any text in the input — server forces enabled=false.
		// Carry the user's autoEvaluate / endpoint / model preferences through so
		// re-enabling later doesn't surprise them with different defaults.
		return {
			enabled: false,
			autoEvaluate: llmAutoEvaluate.value,
			baseUrl: llmBaseUrl.value.trim(),
			model: llmModel.value.trim(),
			defaultBaseUrl: llmDefaultBaseUrl.value.trim(),
			defaultModel: llmDefaultModel.value.trim(),
			systemPrompt: llmSystemPrompt.value,
			dailyTokenLimit: Math.max(0, Number(llmDailyTokenLimit.value) || 0),
			monthlyTokenLimit: Math.max(0, Number(llmMonthlyTokenLimit.value) || 0),
			rcaRequestTimeoutSeconds: Number(rcaRequestTimeoutSeconds.value),
			rcaMaxOutputTokens: Number(rcaMaxOutputTokens.value),
			validationTimeoutSeconds: Number(llmValidationTimeoutSeconds.value),
			clearApiKey: true
		}
	}
	const trimmedKey = llmApiKey.value.trim()
	const request: TLLMConfigRequest = {
		enabled: llmEnabled.value,
		autoEvaluate: llmAutoEvaluate.value,
		baseUrl: llmBaseUrl.value.trim(),
		model: llmModel.value.trim(),
		defaultBaseUrl: llmDefaultBaseUrl.value.trim(),
		defaultModel: llmDefaultModel.value.trim(),
		systemPrompt: llmSystemPrompt.value,
		dailyTokenLimit: Math.max(0, Number(llmDailyTokenLimit.value) || 0),
		monthlyTokenLimit: Math.max(0, Number(llmMonthlyTokenLimit.value) || 0),
		rcaRequestTimeoutSeconds: Number(rcaRequestTimeoutSeconds.value),
		rcaMaxOutputTokens: Number(rcaMaxOutputTokens.value),
		validationTimeoutSeconds: Number(llmValidationTimeoutSeconds.value)
	}
	if (trimmedKey.length > 0) {
		request.apiKey = trimmedKey
	}
	return request
}

type TEngineOverrides = {
	alpha: number
	beta: number
	epsilon: number
	hellingerW?: number
	hellingerBias?: number
	clusterFrequencyMs?: number
	clusterPrompt?: string
	requestTimeoutSeconds?: number
	maxAlarmsPerRequest?: number
	maxOutputTokens?: number
}

// Saves the engine settings; on a rejection notifies the user and returns false.
const saveEngine = async (overrides: TEngineOverrides, llmSaved = false) => {
	const saved = await userStore.setEngineInfo(
		engineName.value,
		hellinger.value,
		overrides
	)
	if (saved) {
		userStore.getEngineInfo()
		return true
	}
	const reason = getLastEngineError()
	notify(
		reason
			? `The engine settings were rejected: ${reason}.`
			: llmSaved
				? 'The LLM configuration was saved, but the engine settings were rejected.'
				: 'Error on saving the settings',
		true
	)
	return false
}

const saveConfiguration = async () => {
	// ALEC-310: both LLM features require a VALIDATED setup, and an edited
	// setup must be validated (or discarded) before anything is saved. The
	// server enforces the same rules; this just fails fast with a pointer.
	if (llmSetupSaveBlockedReason.value) {
		notify(llmSetupSaveBlockedReason.value, true)
		return
	}
	if (llmValidationTimeoutError.value) {
		notify('Fix the validation timeout on the LLM Setup tab before saving.', true)
		return
	}
	if (rcaRequestTimeoutError.value || rcaMaxOutputTokensError.value) {
		notify(
			'Fix the highlighted LLM Root Cause Analysis request limits before saving.',
			true
		)
		return
	}
	if (
		isLlmEngine.value &&
		(clusterIntervalError.value ||
			clusterRequestTimeoutError.value ||
			clusterMaxAlarmsError.value ||
			clusterMaxOutputTokensError.value)
	) {
		notify(
			'Fix the highlighted LLM-based clustering settings before saving.',
			true
		)
		return
	}
	// Saving with the integration enabled means ALEC will start sending alarm
	// data to the configured LLM endpoint and billing against the stored key.
	// Warn before that first request can fire. Skipped when the key is being
	// cleared (the server forces enabled=false in that case) or when local —
	// a local endpoint (e.g. LM Studio at 127.0.0.1 / localhost) bills nothing.
	const willEnableLlm = llmEnabled.value && !llmApiKeyCleared.value
	const isLocalEndpoint = /\/\/(localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1\])/i.test(
		llmBaseUrl.value
	)
	if (willEnableLlm && !isLocalEndpoint) {
		if (
			!window.confirm(
				'LLM Root Cause Analysis is enabled.\n\n' +
					'ALEC will send each new situation to the configured LLM endpoint ' +
					`(${llmBaseUrl.value.trim()}, model ${llmModel.value.trim()}). ` +
					'This calls a third-party provider with your API key and may incur ' +
					'usage charges billed by that provider. You are responsible for any ' +
					'costs on the associated account.\n\n' +
					'Continue and save?'
			)
		) {
			return
		}
	}
	const overrides: TEngineOverrides = {
		alpha: Number(alpha.value),
		beta: Number(beta.value),
		epsilon: Number(epsilon.value)
	}
	if (hellinger.value) {
		overrides.hellingerW = Number(hellingerW.value)
		overrides.hellingerBias = Number(hellingerBias.value)
	}
	// LLM-based clustering carries its own settings (frequency + prompt).
	if (isLlmEngine.value) {
		overrides.clusterFrequencyMs = Number(clusterIntervalSeconds.value) * 1000
		overrides.clusterPrompt = clusterPrompt.value
		overrides.requestTimeoutSeconds = Number(clusterRequestTimeoutSeconds.value)
		overrides.maxAlarmsPerRequest = Number(clusterMaxAlarmsPerRequest.value)
		overrides.maxOutputTokens = Number(clusterMaxOutputTokens.value)
	}
	// Moving to a non-LLM engine saves the engine FIRST: while the stored
	// engine is "llm" the server refuses an LLM configuration that is cleared
	// or not validated, so the engine has to leave "llm" before the key can go.
	const engineFirst = !isLlmEngine.value
	if (engineFirst && !(await saveEngine(overrides))) {
		return
	}
	// Selecting the LLM engine saves the LLM section BEFORE the engine: if the
	// server rejects the LLM configuration, the engine choice must not be
	// persisted — otherwise an "llm" engine could be left running with no
	// usable LLM behind it.
	// Never post the LLM section unless the stored config actually made it into
	// the form — posting the blank initial values would wipe the stored
	// endpoint/model/prompt when only engine settings were being saved.
	const savedLLM = llmConfigLoaded.value
		? await userStore.setLLMConfig(buildLLMRequest())
		: true

	// After a successful LLM save the typed key is now stored server-side;
	// scrub the input + cleared flag so the next save is a no-op rather than
	// re-sending the same secret over the wire.
	if (llmConfigLoaded.value && savedLLM) {
		llmApiKey.value = ''
		llmApiKeyCleared.value = false
		llmApiKeyPresent.value = userStore.llmConfig?.apiKeyPresent ?? false
		llmEnabled.value = userStore.llmConfig?.enabled ?? false
		llmAutoEvaluate.value = userStore.llmConfig?.autoEvaluate ?? true
		llmBaseUrl.value = userStore.llmConfig?.baseUrl ?? ''
		llmModel.value = userStore.llmConfig?.model ?? ''
		llmDefaultBaseUrl.value = userStore.llmConfig?.defaultBaseUrl ?? ''
		llmDefaultModel.value = userStore.llmConfig?.defaultModel ?? ''
		llmDailyTokenLimit.value = userStore.llmConfig?.dailyTokenLimit ?? 0
		llmMonthlyTokenLimit.value = userStore.llmConfig?.monthlyTokenLimit ?? 0
		rcaRequestTimeoutSeconds.value =
			userStore.llmConfig?.rcaRequestTimeoutSeconds ??
			CLUSTER_REQUEST_TIMEOUT.default
		rcaMaxOutputTokens.value =
			userStore.llmConfig?.rcaMaxOutputTokens ?? CLUSTER_MAX_OUTPUT_TOKENS.default
		llmValidationTimeoutSeconds.value =
			userStore.llmConfig?.validationTimeoutSeconds ?? VALIDATION_TIMEOUT_DEFAULT
		if (userStore.llmConfig?.defaultSystemPrompt) {
			llmDefaultSystemPrompt.value = userStore.llmConfig.defaultSystemPrompt
		}
		llmSystemPrompt.value =
			userStore.llmConfig?.systemPrompt ?? llmSystemPrompt.value
		// The scrub above changes the setup fingerprint (the typed key is gone);
		// re-anchor a displayed validation result to the saved form so it is
		// not reported as stale — what was validated is exactly what got stored.
		if (llmValidationResult.value) {
			llmSetupCheckedFingerprint.value = llmSetupFingerprint.value
		}
		// Refresh the usage rollup — enabling/disabling doesn't generate calls
		// immediately, but the next render should reflect any usage that
		// arrived since the page loaded.
		userStore.getLLMUsage(30)
	}

	if (!savedLLM) {
		const reason = getLastLlmConfigError()
		const outcome = engineFirst
			? 'The engine settings were saved.'
			: 'Nothing was saved.'
		notify(
			reason
				? `The LLM configuration was rejected: ${reason}. ${outcome}`
				: `The LLM configuration was rejected — enabling the integration requires a validated endpoint, model and API key. ${outcome}`,
			true
		)
		return
	}

	if (engineFirst || (await saveEngine(overrides, llmConfigLoaded.value))) {
		notify('The settings were saved!', false)
		// The saved limits restart the engine; refresh its status banner now
		// rather than at the next poll.
		userStore.getClusterStatus()
	}
}

const handleCloseAllSituations = async () => {
	if (
		!window.confirm(
			'Close all open situations? This marks every non-rejected, non-accepted situation as REJECTED. Cannot be undone.'
		)
	) {
		return
	}
	const ok = await closeAllOpenSituations()
	notify(
		ok ? 'All open situations were closed.' : 'Failed to close situations.',
		!ok
	)
}

const handleReEvaluate = async () => {
	if (
		!window.confirm(
			'Re-evaluate all open alarms with the current correlation variables? The engine will pause and re-process active alarms.'
		)
	) {
		return
	}
	const ok = await reEvaluateAllOpenAlarms()
	notify(
		ok
			? 'Engine re-initialized. Alarms are being re-evaluated.'
			: 'Failed to re-evaluate alarms.',
		!ok
	)
}
</script>
<template>
	<SituationListBtn />
	<div class="container">
		<h3 data-test="page-title">ALEC Configuration</h3>
		<!-- ALEC-310: an LLM feature is selected but its setup is not validated
		     (record gone, upgrade, or the key is being cleared): say what to do. -->
		<div
			v-if="llmNotValidatedNotice"
			class="llm-not-validated-banner"
			data-test="llm-not-validated-banner"
		>
			<FeatherIcon :icon="Icons.Help" class="result-icon" />
			<span>{{ llmNotValidatedNotice }}</span>
		</div>

		<!-- An edited, unvalidated LLM setup locks the user on the LLM Setup tab
		     (ALEC-310): validate it, or discard the changes, to leave. The guard
		     runs in the capture phase, ahead of Feather's own tab handlers.
		     FeatherTab's `disabled` prop is read once at registration, so it
		     cannot be toggled at runtime — the tabs are grayed with a class. -->
		<FeatherTabContainer
			data-test="config-tabs"
			@click.capture="guardTabSwitch"
			@keydown.capture="guardTabSwitch"
		>
			<template v-slot:tabs>
				<FeatherTab
					:class="{ 'tab-locked': llmSetupLocked }"
					data-test="tab-engine"
				>
					Correlation Engine
				</FeatherTab>
				<FeatherTab
					:class="{ 'tab-locked': llmSetupLocked }"
					data-test="tab-llm"
				>
					LLM Root Cause Analysis
				</FeatherTab>
				<FeatherTab data-test="tab-llm-setup">LLM Setup</FeatherTab>
			</template>

			<!-- Tab 1 — Correlation Engine -->
			<FeatherTabPanel class="config-panel">
			<div class="section">
				<div class="title-row">
					<div class="title">
						Choose the correlation engine that ALEC will use (see
						<a target="_blank" :href="CONST.URL_DOCUMENTATION"
							>Correlation Engines documentation</a
						>
						for more information):
					</div>
					<button
						type="button"
						class="icon-btn help-icon"
						:aria-expanded="showEngineHelp"
						aria-label="About the correlation engines and Hellinger distance"
						data-test="engine-help"
						@click="showEngineHelp = !showEngineHelp"
					>
						<FeatherIcon :icon="Icons.Help" />
					</button>
				</div>
				<div
					v-if="showEngineHelp"
					class="help-popover"
					data-test="engine-help-popover"
				>
					<ul>
						<li>
							<strong>Clustering</strong> — the default engine. It runs the
							DBSCAN algorithm over recent alarms and groups them into a
							situation when they are close in both time and network topology.
							Tune how aggressively it groups with the Correlation variables
							below.
						</li>
						<li>
							<strong>Hellinger distance</strong> — an optional, more refined way
							for the Clustering engine to measure how far apart two alarms are.
							Rather than a plain time/topology distance, it compares the
							statistical distribution of each alarm's surroundings, which helps
							separate unrelated alarms that merely happen to occur close
							together. Enable it with the checkbox; it adds two extra tuning
							variables (Hellinger w and bias). Only the Clustering engine
							supports it.
						</li>
						<li>
							<strong>LLM Based (Experimental)</strong> — instead of DBSCAN, a large language
							model groups active alarms into situations using the topology and
							alarm data. Requires a configured LLM (LLM Setup tab) and replaces
							the Correlation variables with a re-clustering frequency and an
							editable prompt. Separate from <em>LLM Root Cause Analysis</em> on
							the other tab, which explains situations an engine already built.
							Only one engine runs at a time.
						</li>
					</ul>
				</div>
			<FeatherRadioGroup vertical v-model="engineName" label="" hideLabel>
				<FeatherRadio class="radio-item" :value="CONST.ENGINE_DBSCAN"
					>Clustering</FeatherRadio
				>
				<FeatherCheckbox
					v-model="hellinger"
					:disabled="!isClustering"
					class="checkbox"
				>
					<div class="hellinger">
						<strong>Hellinger distance</strong>
					</div>
				</FeatherCheckbox>
				<!-- Grayed out until the LLM setup is validated (ALEC-310); stays
				     operable while selected so the user can switch away. -->
				<FeatherRadio
					class="radio-item"
					:value="CONST.ENGINE_LLM"
					:disabled="!llmValidated && !isLlmEngine"
					data-test="engine-llm"
				>
					LLM Based (Experimental)
				</FeatherRadio>
			</FeatherRadioGroup>
			<div
				v-if="!llmValidated"
				class="caption llm-engine-hint"
				data-test="llm-engine-requires-validation"
			>
				LLM Based clustering requires a validated LLM. Set the endpoint, model
				and API key on the <strong>LLM Setup</strong> tab and click
				<strong>Validate key</strong> first.
			</div>
			</div>

			<!-- LLM-based clustering settings (only when that engine is selected
			     AND its LLM is validated; otherwise the banner above says what to
			     do — no second message here). -->
			<div
				v-if="isLlmEngine && llmValidated"
				class="section"
				data-test="llm-cluster-section"
			>
				<div class="title">LLM-based clustering</div>
				<div class="llm-help">
					Instead of DBSCAN, ALEC asks the configured LLM to group active
					alarms into situations using the network topology and the alarms
					themselves. Only the topology graph and alarms are sent. Existing
					situations are not modified.
				</div>
				<div class="llm-field-block">
					<span class="llm-field-label">Re-cluster interval</span>
					<div class="variables">
						<FeatherInput
							v-model="clusterIntervalSeconds"
							type="number"
							label="Interval (seconds)"
							:min="CLUSTER_INTERVAL.min"
							:max="CLUSTER_INTERVAL.max"
							:error="clusterIntervalError"
							data-test="llm-cluster-frequency"
						/>
					</div>
					<div class="llm-prompt-help">
						How often ALEC sends the current alarms + topology to the LLM:
						{{ CLUSTER_INTERVAL.min }} to {{ CLUSTER_INTERVAL.max }} seconds
						(default {{ CLUSTER_INTERVAL.default }}). A shorter interval means
						fresher situations but more token usage (counts against your LLM
						Setup budget).
					</div>
					<div
						v-if="clusterIntervalError"
						class="llm-prompt-help"
						role="alert"
						data-test="llm-cluster-frequency-error"
					>
						<strong>Interval (seconds):</strong>
						{{ clusterIntervalError }}
					</div>
				</div>
				<div class="llm-field-block" data-test="llm-cluster-request-limits">
					<span class="llm-field-label">Request limits</span>
					<div class="llm-prompt-help">
						The request timeout covers the whole answer: the model has to read
						the alarms and finish its reply within it. If the log reports
						clustering timeouts, raise the timeout or send fewer alarms per
						request. When more alarms are active than the maximum, only the
						most recent ones are clustered. Maximum output tokens caps the
						length of the model's answer; an answer cut off at the cap is
						discarded, so leave it at 0 (no limit) unless your provider
						requires one.
					</div>
					<div class="variables">
						<FeatherInput
							v-model="clusterRequestTimeoutSeconds"
							type="number"
							label="Timeout (seconds)"
							:min="CLUSTER_REQUEST_TIMEOUT.min"
							:max="CLUSTER_REQUEST_TIMEOUT.max"
							:error="clusterRequestTimeoutError"
							data-test="llm-cluster-request-timeout"
						/>
						<FeatherInput
							v-model="clusterMaxAlarmsPerRequest"
							type="number"
							label="Maximum alarms"
							:min="CLUSTER_MAX_ALARMS.min"
							:max="CLUSTER_MAX_ALARMS.max"
							:error="clusterMaxAlarmsError"
							data-test="llm-cluster-max-alarms"
						/>
						<FeatherInput
							v-model="clusterMaxOutputTokens"
							type="number"
							label="Maximum output tokens"
							:min="0"
							:max="CLUSTER_MAX_OUTPUT_TOKENS.max"
							:error="clusterMaxOutputTokensError"
							data-test="llm-cluster-max-output-tokens"
						/>
					</div>
					<div class="llm-prompt-help" data-test="llm-cluster-request-limits-range">
						Timeout: {{ CLUSTER_REQUEST_TIMEOUT.min }} to
						{{ CLUSTER_REQUEST_TIMEOUT.max }} seconds (default
						{{ CLUSTER_REQUEST_TIMEOUT.default }}). Maximum alarms:
						{{ CLUSTER_MAX_ALARMS.min }} to {{ CLUSTER_MAX_ALARMS.max }} (default
						{{ CLUSTER_MAX_ALARMS.default }}). Maximum output tokens: 0 for no
						limit (default), or {{ CLUSTER_MAX_OUTPUT_TOKENS.min }} to
						{{ CLUSTER_MAX_OUTPUT_TOKENS.max }}.
					</div>
					<div
						v-if="clusterRequestTimeoutError"
						class="llm-prompt-help"
						role="alert"
						data-test="llm-cluster-request-timeout-error"
					>
						<strong>Timeout (seconds):</strong> {{ clusterRequestTimeoutError }}
					</div>
					<div
						v-if="clusterMaxAlarmsError"
						class="llm-prompt-help"
						role="alert"
						data-test="llm-cluster-max-alarms-error"
					>
						<strong>Maximum alarms:</strong> {{ clusterMaxAlarmsError }}
					</div>
					<div
						v-if="clusterMaxOutputTokensError"
						class="llm-prompt-help"
						role="alert"
						data-test="llm-cluster-max-output-tokens-error"
					>
						<strong>Maximum output tokens:</strong>
						{{ clusterMaxOutputTokensError }}
					</div>
				</div>
				<div class="llm-prompt-block" data-test="llm-cluster-prompt-block">
					<div class="llm-prompt-header">
						<span class="llm-prompt-label">Clustering prompt</span>
						<button
							type="button"
							class="llm-prompt-reset"
							:disabled="!clusterPromptIsCustom"
							data-test="llm-cluster-prompt-reset"
							@click="resetClusterPromptToDefault"
						>
							<FeatherIcon :icon="Icons.Restore" class="reset-inline-icon" />
							Reset to default
						</button>
					</div>
					<div class="llm-prompt-help">
						Instructions sent to the model for clustering. Customize it to add
						site-specific context, or clear it to fall back to the default.
					</div>
					<FeatherTextarea
						v-model="clusterPrompt"
						label="Clustering prompt"
						hideLabel
						rows="10"
						data-test="llm-cluster-prompt"
						class="llm-prompt-textarea"
					/>
				</div>
			</div>

			<!-- Correlation variables (Clustering only) -->
			<div v-if="isClustering" class="section" data-test="variables-section">
				<div class="title-row">
					<div class="title">Correlation variables</div>
					<button
						type="button"
						class="icon-btn help-icon"
						:aria-expanded="showHelp"
						aria-label="Show help for correlation variables"
						data-test="variables-help"
						@click="showHelp = !showHelp"
					>
						<FeatherIcon :icon="Icons.Help" />
					</button>
					<button
						type="button"
						class="icon-btn reset-icon"
						aria-label="Reset correlation variables to defaults"
						data-test="variables-reset"
						@click="resetVariablesToDefaults"
					>
						<FeatherIcon :icon="Icons.Restore" />
					</button>
				</div>
				<div
					v-if="showHelp"
					class="help-popover"
					data-test="variables-help-popover"
				>
					<ul>
						<li>
							<strong>Alpha (α)</strong> — overall scaling of inter-alarm
							distance. Higher α &rarr; more conservative clustering (fewer
							clusters). <em>Default: {{ ENGINE_DEFAULTS.alpha }}</em>
						</li>
						<li>
							<strong>Beta (β)</strong> — weight between time (β) and topology
							(1−β), in <code>[0, 1]</code>. Higher β emphasises time proximity;
							lower β emphasises topology. <em>Default: {{ ENGINE_DEFAULTS.beta }}</em>
						</li>
						<li>
							<strong>Epsilon (ε)</strong> — DBScan radius. Higher ε clusters more
							aggressively; lower ε produces smaller, tighter clusters.
							<em>Default: {{ ENGINE_DEFAULTS.epsilon }}</em>
						</li>
						<template v-if="showHellingerVars">
							<li data-test="help-hellinger-w">
								<strong>Hellinger w</strong> — variance scaling coefficient used
								by the Hellinger distance measure. Larger values flatten the
								distribution comparison. <em>Default: {{ ENGINE_DEFAULTS.hellingerW }}</em>
							</li>
							<li data-test="help-hellinger-bias">
								<strong>Hellinger bias</strong> — additive offset applied inside
								the Hellinger distance. Tunes the baseline separation between
								alarms. <em>Default: {{ ENGINE_DEFAULTS.hellingerBias }}</em>
							</li>
						</template>
					</ul>
				</div>
				<div class="variables">
					<FeatherInput
						v-model="alpha"
						type="number"
						label="Alpha"
						data-test="variable-alpha"
					/>
					<FeatherInput
						v-model="beta"
						type="number"
						label="Beta"
						data-test="variable-beta"
					/>
					<FeatherInput
						v-model="epsilon"
						type="number"
						label="Epsilon"
						data-test="variable-epsilon"
					/>
					<FeatherInput
						v-if="showHellingerVars"
						v-model="hellingerW"
						type="number"
						label="Hellinger w"
						data-test="variable-hellinger-w"
					/>
					<FeatherInput
						v-if="showHellingerVars"
						v-model="hellingerBias"
						type="number"
						label="Hellinger bias"
						data-test="variable-hellinger-bias"
					/>
				</div>
			</div>
			</FeatherTabPanel>

			<!-- Tab 2 — LLM Root Cause Analysis -->
			<FeatherTabPanel class="config-panel">
		<div class="section" data-test="llm-section">
			<div class="title-row">
				<div class="title">LLM Root Cause Analysis</div>
				<button
					type="button"
					class="icon-btn help-icon"
					:aria-expanded="showLLMKeyHelp"
					aria-label="How to get an API key"
					data-test="llm-key-help"
					@click="showLLMKeyHelp = !showLLMKeyHelp"
				>
					<FeatherIcon :icon="Icons.Help" />
				</button>
			</div>
			<div class="llm-help">
				ALEC can automatically or manually request root cause analysis and a
				suggested resolution strategy from a large language model (LLM), shown on
				each situation's <em>AI Suggestions</em> tab. It uses the LLM configured
				on the <em>LLM Setup</em> tab.
			</div>
			<div
				v-if="showLLMKeyHelp"
				class="help-popover"
				data-test="llm-key-help-popover"
			>
				<p class="help-intro">
					When enabled, ALEC sends each new situation's alarms to the configured
					LLM and shows up to three probable root causes and resolutions on the
					situation's <em>AI Suggestions</em> tab.
				</p>
				<ul>
					<li>
						<em>Automatically AI Evaluate new situations</em>: when on, every new
						situation is analyzed as it is created; when off, analysis runs only
						when you click <em>Re-evaluate</em> on a situation's AI Suggestions tab.
					</li>
					<li>
						Customize the <em>System prompt</em> below to add site-specific
						context (topology, naming conventions, escalation policy).
					</li>
					<li>
						Requires a configured LLM — set the endpoint, model and API key on
						the <em>LLM Setup</em> tab first.
					</li>
				</ul>
			</div>
			<!-- Grayed out until the LLM setup is validated (ALEC-310). Only when
			     OFF: turning the integration off must always be possible, even
			     after the endpoint/model/key that once backed it were changed
			     or cleared. -->
			<FeatherCheckbox
				v-model="llmEnabled"
				:disabled="llmCannotEnable && !llmEnabled"
				class="checkbox"
				data-test="llm-enabled"
			>
				<strong>LLM Enabled Root Cause Analysis</strong>
			</FeatherCheckbox>
			<FeatherCheckbox
				v-model="llmAutoEvaluate"
				:disabled="!llmEnabled"
				class="checkbox sub-checkbox"
				data-test="llm-auto-evaluate"
			>
				Automatically AI Evaluate new situations
			</FeatherCheckbox>
			<div
				v-if="llmCannotEnable"
				class="caption"
				data-test="llm-no-key-hint"
			>
				Requires a validated LLM. Go to the <strong>LLM Setup</strong> tab, set
				an endpoint, model and API key, and click
				<strong>Validate key</strong> first.
			</div>
			<div class="llm-field-block" data-test="llm-rca-request-limits">
				<span class="llm-field-label">Request limits</span>
				<div class="llm-prompt-help">
					The request timeout covers the whole answer for one situation. If an
					analysis fails with a timeout, raise it or use a faster model.
					Maximum output tokens caps the length of the model's answer; an
					answer cut off at the cap fails, so leave it at 0 (no limit) unless
					your provider requires one.
				</div>
				<div class="variables">
					<FeatherInput
						v-model="rcaRequestTimeoutSeconds"
						type="number"
						label="Timeout (seconds)"
						:min="CLUSTER_REQUEST_TIMEOUT.min"
						:max="CLUSTER_REQUEST_TIMEOUT.max"
						:error="rcaRequestTimeoutError"
						data-test="llm-rca-request-timeout"
					/>
					<FeatherInput
						v-model="rcaMaxOutputTokens"
						type="number"
						label="Maximum output tokens"
						:min="0"
						:max="CLUSTER_MAX_OUTPUT_TOKENS.max"
						:error="rcaMaxOutputTokensError"
						data-test="llm-rca-max-output-tokens"
					/>
				</div>
				<div class="llm-prompt-help" data-test="llm-rca-request-limits-range">
					Timeout: {{ CLUSTER_REQUEST_TIMEOUT.min }} to
					{{ CLUSTER_REQUEST_TIMEOUT.max }} seconds (default
					{{ CLUSTER_REQUEST_TIMEOUT.default }}). Maximum output tokens: 0 for
					no limit (default), or {{ CLUSTER_MAX_OUTPUT_TOKENS.min }} to
					{{ CLUSTER_MAX_OUTPUT_TOKENS.max }}.
				</div>
				<div
					v-if="rcaRequestTimeoutError"
					class="llm-prompt-help"
					role="alert"
					data-test="llm-rca-request-timeout-error"
				>
					<strong>Timeout (seconds):</strong> {{ rcaRequestTimeoutError }}
				</div>
				<div
					v-if="rcaMaxOutputTokensError"
					class="llm-prompt-help"
					role="alert"
					data-test="llm-rca-max-output-tokens-error"
				>
					<strong>Maximum output tokens:</strong> {{ rcaMaxOutputTokensError }}
				</div>
			</div>
			<div class="llm-prompt-block" data-test="llm-prompt-block">
				<div class="llm-prompt-header">
					<span class="llm-prompt-label">System prompt</span>
					<button
						type="button"
						class="llm-prompt-reset"
						:disabled="!llmSystemPromptIsCustom"
						data-test="llm-prompt-reset"
						@click="resetSystemPromptToDefault"
					>
						<FeatherIcon :icon="Icons.Restore" class="reset-inline-icon" />
						Reset to default
					</button>
				</div>
				<div class="llm-prompt-help">
					Instructions sent to the model for every analysis. Customize it to add
					site-specific context (your topology, naming conventions, escalation
					policy, vendors in use). Leave it as the default, or clear it to fall
					back to the default.
				</div>
				<FeatherTextarea
					v-model="llmSystemPrompt"
					label="System prompt"
					hideLabel
					rows="12"
					data-test="llm-system-prompt"
					class="llm-prompt-textarea"
				/>
			</div>
		</div>
			</FeatherTabPanel>

			<!-- Tab 3 — LLM Setup (shared connection, used by all LLM features) -->
			<FeatherTabPanel class="config-panel">
		<div class="section" data-test="llm-setup-section">
			<div class="title-row">
				<div class="title">LLM Setup</div>
				<button
					type="button"
					class="icon-btn help-icon"
					:aria-expanded="showSetupHelp"
					aria-label="About the shared LLM connection"
					data-test="llm-setup-help"
					@click="showSetupHelp = !showSetupHelp"
				>
					<FeatherIcon :icon="Icons.Help" />
				</button>
			</div>
			<div class="llm-help">
				Configure the LLM connection shared by ALEC's LLM features (root cause
				analysis and, later, LLM-based clustering). ALEC works with any
				OpenAI-compatible, API-enabled LLM — commercial or locally hosted — and
				does not endorse any particular model. The endpoint, model and API key
				are stored on the OpenNMS server and apply to all users of this plugin.
			</div>
			<div
				v-if="showSetupHelp"
				class="help-popover"
				data-test="llm-setup-help-popover"
			>
				<ul>
					<li>
						Point ALEC at any service exposing an OpenAI-compatible
						<code>/chat/completions</code> API — a hosted provider (OpenAI,
						Anthropic, OpenRouter, …) or a local server (LM Studio, Ollama, …).
						The Endpoint and Model <em>▾</em> menus list common choices, but you
						can type any value.
					</li>
					<li>
						The model must support <em>tool/function calling</em>. Click
						<em>Validate key</em> to confirm the endpoint, model and key work
						before saving.
					</li>
					<li>
						The API key is stored on the OpenNMS server and never shown again.
					</li>
					<li>
						Set an optional <em>Daily</em> or <em>Monthly token limit</em> to cap
						spend — when usage reaches a limit ALEC stops sending LLM requests
						until the period resets. 0 means no limit.
					</li>
				</ul>
			</div>

			<!-- Endpoint: free-text + curated provider suggestions -->
			<div class="llm-field-block">
				<div class="llm-field-header">
					<span class="llm-field-label">Endpoint (OpenAI-compatible base URL)</span>
					<div class="llm-field-actions">
						<button
							type="button"
							class="llm-prompt-reset"
							:disabled="!canResetBaseUrl"
							data-test="llm-base-url-reset"
							@click="resetBaseUrlToDefault"
						>
							<FeatherIcon :icon="Icons.Restore" class="reset-inline-icon" />
							Reset to default
						</button>
						<button
							type="button"
							class="llm-prompt-reset"
							:disabled="!canSetBaseUrlDefault"
							data-test="llm-base-url-set-default"
							@click="setBaseUrlDefault"
						>
							<FeatherIcon :icon="Icons.MarkComplete" class="reset-inline-icon" />
							Set as default
						</button>
					</div>
				</div>
				<div class="llm-combo">
					<FeatherInput
						v-model="llmBaseUrl"
						label="Endpoint (OpenAI-compatible base URL)"
						hideLabel
						data-test="llm-base-url"
						class="llm-combo-input"
					/>
					<button
						type="button"
						class="llm-combo-toggle"
						:aria-expanded="showEndpointMenu"
						aria-label="Show endpoint suggestions"
						data-test="llm-base-url-suggest"
						@click="showEndpointMenu = !showEndpointMenu"
					>
						<FeatherIcon :icon="Icons.ExpandMore" />
					</button>
					<ul
						v-if="showEndpointMenu"
						class="llm-combo-menu"
						data-test="llm-base-url-menu"
					>
						<li class="llm-combo-hint">Common providers — or type your own</li>
						<li
							v-for="p in endpointOptions"
							:key="p.baseUrl"
							class="llm-combo-item"
							@click="pickEndpoint(p.baseUrl)"
						>
							<span class="llm-combo-item-main">{{ p.name }}</span>
							<span class="llm-combo-item-sub">
								<code>{{ p.baseUrl }}</code> · {{ p.keyHint }}
							</span>
						</li>
					</ul>
				</div>
			</div>

			<!-- Model: free-text + suggestions contextual to the endpoint -->
			<div class="llm-field-block">
				<div class="llm-field-header">
					<span class="llm-field-label">Model</span>
					<div class="llm-field-actions">
						<button
							type="button"
							class="llm-prompt-reset"
							:disabled="!canResetModel"
							data-test="llm-model-reset"
							@click="resetModelToDefault"
						>
							<FeatherIcon :icon="Icons.Restore" class="reset-inline-icon" />
							Reset to default
						</button>
						<button
							type="button"
							class="llm-prompt-reset"
							:disabled="!canSetModelDefault"
							data-test="llm-model-set-default"
							@click="setModelDefault"
						>
							<FeatherIcon :icon="Icons.MarkComplete" class="reset-inline-icon" />
							Set as default
						</button>
					</div>
				</div>
				<div class="llm-combo">
					<FeatherInput
						v-model="llmModel"
						label="Model"
						hideLabel
						data-test="llm-model"
						class="llm-combo-input"
					/>
					<button
						type="button"
						class="llm-combo-toggle"
						:aria-expanded="showModelMenu"
						aria-label="Show model suggestions"
						data-test="llm-model-suggest"
						@click="showModelMenu = !showModelMenu"
					>
						<FeatherIcon :icon="Icons.ExpandMore" />
					</button>
					<ul
						v-if="showModelMenu"
						class="llm-combo-menu"
						data-test="llm-model-menu"
					>
						<template v-if="modelOptions.length">
							<li class="llm-combo-hint">
								Suggested for {{ matchedProvider?.name }} — or type your own
							</li>
							<li
								v-for="m in modelOptions"
								:key="m.id"
								class="llm-combo-item"
								@click="pickModel(m.id)"
							>
								<span class="llm-combo-item-main"><code>{{ m.id }}</code></span>
							</li>
						</template>
						<li v-else class="llm-combo-hint">
							No preset models for this endpoint — type your model id. For a
							local server (LM Studio, Ollama) copy it from the server's loaded-model list.
						</li>
					</ul>
				</div>
			</div>
			<div class="llm-key-match-hint" data-test="llm-key-match-hint">
				Your API key must come from the same provider as the Endpoint above —
				an Anthropic key (<code>sk-ant-…</code>) for
				<code>api.anthropic.com</code> (the default), an OpenRouter key
				(<code>sk-or-…</code>) for <code>openrouter.ai</code>, or an OpenAI
				key for <code>api.openai.com</code>.
			</div>
			<div class="llm-key-row">
				<FeatherInput
					v-model="llmApiKey"
					type="password"
					autocomplete="new-password"
					:label="
						llmApiKeyPresent && !llmApiKeyCleared
							? 'API key — saved (paste a new key to replace)'
							: 'API key'
					"
					data-test="llm-api-key"
					class="llm-key-input"
				/>
				<FeatherButton
					v-if="llmApiKeyPresent && !llmApiKeyCleared"
					secondary
					data-test="llm-clear-key"
					@click="clearLLMApiKey"
				>
					Clear Key
				</FeatherButton>
			</div>
			<!-- ALEC-310: back to the empty state in one step (confirmed, then Save). -->
			<div v-if="llmSetupHasAnything" class="llm-remove-row">
				<span class="caption llm-remove-caption">
					Clears the key, endpoint, model and defaults, turns Root Cause Analysis
					off and switches the engine to Clustering. Takes effect on Save.
				</span>
				<FeatherButton
					secondary
					data-test="llm-remove-config"
					@click="removeLlmConfiguration"
				>
					Remove LLM configuration
				</FeatherButton>
			</div>
			<div class="llm-validation-timeout" data-test="llm-validation-timeout-block">
				<div class="variables">
					<FeatherInput
						v-model="llmValidationTimeoutSeconds"
						type="number"
						label="Timeout (seconds)"
						:min="CLUSTER_REQUEST_TIMEOUT.min"
						:max="CLUSTER_REQUEST_TIMEOUT.max"
						:error="llmValidationTimeoutError"
						data-test="llm-validation-timeout"
					/>
				</div>
				<div class="llm-prompt-help" data-test="llm-validation-timeout-range">
					Validation timeout: how long <em>Validate key</em> waits for the
					model's answer,
					{{ CLUSTER_REQUEST_TIMEOUT.min }} to {{ CLUSTER_REQUEST_TIMEOUT.max }}
					seconds (default {{ VALIDATION_TIMEOUT_DEFAULT }}). Raise it for a
					slow or locally run model.
				</div>
				<div
					v-if="llmValidationTimeoutError"
					class="llm-prompt-help"
					role="alert"
					data-test="llm-validation-timeout-error"
				>
					<strong>Timeout (seconds):</strong>
					{{ llmValidationTimeoutError }}
				</div>
			</div>
			<div class="llm-validate-row">
				<FeatherButton
					secondary
					:disabled="llmValidating || llmCannotValidate || !!llmValidationTimeoutError"
					data-test="llm-validate-btn"
					@click="validateLlm"
				>
					{{ llmValidating ? 'Validating…' : 'Validate key' }}
				</FeatherButton>
				<span
					v-if="llmCannotValidate"
					class="caption"
					data-test="llm-validate-hint"
				>
					Enter an API key to validate.
				</span>
				<span
					v-else-if="llmValidationResult"
					class="llm-validate-result"
					:class="llmValidationResult.ok ? 'is-ok' : 'is-error'"
					data-test="llm-validate-result"
				>
					<FeatherIcon
						:icon="llmValidationResult.ok ? Icons.MarkComplete : Icons.Help"
						class="result-icon"
					/>
					{{ llmValidationResult.message }}
				</span>
				<span
					v-if="llmValidationStale && !llmCannotValidate"
					class="caption"
					data-test="llm-validate-stale"
				>
					The settings changed since the last validation — validate again.
				</span>
			</div>
			<!-- ALEC-310: always say whether the setup counts as validated. -->
			<div
				class="llm-validation-status"
				:class="llmValidated ? 'is-ok' : 'is-warn'"
				data-test="llm-validation-status"
			>
				<FeatherIcon
					:icon="llmValidated ? Icons.MarkComplete : Icons.Help"
					class="result-icon"
				/>
				<span v-if="llmValidated">
					Validated — this endpoint, model and API key passed
					<strong>Validate key</strong>. LLM features can be enabled.
				</span>
				<span v-else>
					Not validated — click <strong>Validate key</strong> before enabling
					LLM Root Cause Analysis or LLM Based clustering.
				</span>
			</div>
			<div
				v-if="llmSetupLocked"
				class="llm-setup-locked"
				data-test="llm-setup-locked-hint"
			>
				<span>
					The LLM setup changed. Validate the key to keep the changes, or
					discard them, before leaving this tab or saving.
				</span>
				<FeatherButton
					secondary
					data-test="llm-discard-setup"
					@click="discardLlmSetupChanges"
				>
					Discard changes
				</FeatherButton>
			</div>
			<div
				v-if="llmApiKeyPresent && !llmApiKeyCleared"
				class="llm-key-saved"
				data-test="llm-key-saved"
			>
				<FeatherIcon :icon="Icons.MarkComplete" class="saved-icon" />
				<span>
					API key on file. The stored key is never sent back to the browser —
					leave the field blank to keep it, or paste a new one to replace it.
				</span>
			</div>
			<!-- A pending clear/remove: say what Save will do, and offer the way
			     back (Discard restores the stored key, setup and engine). -->
			<div
				v-if="llmApiKeyCleared"
				class="llm-setup-locked"
				data-test="llm-cleared-hint"
			>
				<span>
					Stored API key will be removed on save, together with the record of
					its validation. LLM Root Cause Analysis is now off; LLM Based
					clustering must be switched to Clustering before saving.
				</span>
				<FeatherButton
					secondary
					data-test="llm-discard-setup"
					@click="discardLlmSetupChanges"
				>
					Discard changes
				</FeatherButton>
			</div>

			<!-- Token budget (shared across all LLM features) -->
			<div class="llm-field-block llm-limits" data-test="llm-token-limits">
				<span class="llm-field-label">Token budget (0 = no limit)</span>
				<div class="llm-prompt-help">
					Caps total LLM tokens ALEC may consume. When a limit is reached, ALEC
					stops sending LLM requests until the day/month resets and warns on the
					main page.
				</div>
				<div class="variables">
					<FeatherInput
						v-model="llmDailyTokenLimit"
						type="number"
						label="Daily token limit"
						data-test="llm-daily-limit"
					/>
					<FeatherInput
						v-model="llmMonthlyTokenLimit"
						type="number"
						label="Monthly token limit"
						data-test="llm-monthly-limit"
					/>
				</div>
			</div>

			<div
				v-if="userStore.llmUsage"
				class="llm-usage"
				data-test="llm-usage"
			>
				<div class="usage-summary">
					<span class="usage-label">Last {{ userStore.llmUsage.daysWindow }} days:</span>
					<span
						class="usage-tokens"
						:title="`${userStore.llmUsage.totalTokens.toLocaleString()} tokens`"
						data-test="llm-usage-tokens"
					>
						{{ humanizeTokens(userStore.llmUsage.totalTokens) }} tokens
					</span>
					<!--
						Cost estimate intentionally hidden for now — dollar-value
						estimation is being reworked separately. Keep the markup so it
						can be restored once the new cost model lands.
					<span
						class="usage-cost"
						:title="userStore.llmUsage.pricingNote"
						data-test="llm-usage-cost"
					>
						({{ formatUsd(userStore.llmUsage.estimatedCostUsd) }})
					</span>
					-->

					<button
						type="button"
						class="usage-toggle"
						@click="showUsageDetails = !showUsageDetails"
						data-test="llm-usage-toggle"
					>
						{{ showUsageDetails ? 'hide details' : 'show details' }}
					</button>
				</div>
				<dl
					v-if="showUsageDetails"
					class="usage-details"
					data-test="llm-usage-details"
				>
					<div>
						<dt>Input</dt>
						<dd>{{ humanizeTokens(userStore.llmUsage.inputTokens) }}</dd>
					</div>
					<div>
						<dt>Output</dt>
						<dd>{{ humanizeTokens(userStore.llmUsage.outputTokens) }}</dd>
					</div>
					<div>
						<dt>Cache read</dt>
						<dd>{{ humanizeTokens(userStore.llmUsage.cacheReadInputTokens) }}</dd>
					</div>
					<div>
						<dt>Cache create</dt>
						<dd>{{ humanizeTokens(userStore.llmUsage.cacheCreationInputTokens) }}</dd>
					</div>
					<div>
						<dt>Calls</dt>
						<dd>
							{{ userStore.llmUsage.calls }}
							<span class="muted"
								>({{ userStore.llmUsage.successfulCalls }} ok /
								{{ userStore.llmUsage.failedCalls }} failed)</span
							>
						</dd>
					</div>
					<div>
						<dt>Cache hit</dt>
						<dd>{{ (userStore.llmUsage.cacheHitRatio * 100).toFixed(0) }}%</dd>
					</div>
					<!--
						Pricing note hidden alongside the dollar estimate above — see note
						on the usage-cost span. Restore with the new cost model.
					<div class="pricing-note">
						{{ userStore.llmUsage.pricingNote }}
					</div>
					-->

				</dl>
			</div>
		</div>
			</FeatherTabPanel>
		</FeatherTabContainer>

		<div class="action-row">
			<FeatherButton
				secondary
				data-test="close-all-btn"
				@click="handleCloseAllSituations"
			>
				Close All Open Situations
			</FeatherButton>
			<FeatherButton
				secondary
				data-test="reevaluate-btn"
				@click="handleReEvaluate"
			>
				Re-Evaluate All Open Alarms
			</FeatherButton>
			<FeatherButton
				primary
				class="save-btn"
				data-test="save-btn"
				@click="saveConfiguration"
			>
				<FeatherIcon :icon="Icons.MarkComplete" class="icon" />
				<span>Save Changes</span>
			</FeatherButton>
		</div>
		<FeatherSnackbar
			v-model="showNotification"
			right
			:error="isError"
			:timeout="6000"
		>
			{{ message }}
			<template v-slot:button>
				<FeatherButton @click="showNotification = false" text
					>dismiss</FeatherButton
				>
			</template>
		</FeatherSnackbar>
	</div>
</template>

<style lang="scss" scoped>
@use '@/styles/variables.scss';

.container {
	display: flex;
	padding-top: 20px;
	flex-direction: column;
	border: 1px solid variables.$border-grey;
	background-color: var(--feather-surface);
	min-height: 650px;
	padding: 20px;
	// Wider box so the form uses the horizontal space and the user scrolls less.
	// Responsive: capped at 1100px but shrinks on narrow viewports.
	width: min(1100px, 94vw);
	margin: 20px auto;
}

.section {
	margin-top: 30px;
	border: 1px solid variables.$border-grey;
	padding: 10px 15px;
}

.title {
	font-size: 16px;
	font-weight: 600;
}

.radio-item {
	margin-bottom: 0 !important;
}

.checkbox {
	margin-left: var(--feather-spacing-l);
	margin-bottom: var(--feather-spacing-l) !important;
}

.sub-checkbox {
	margin-left: calc(var(--feather-spacing-l) * 2);
	margin-top: 4px;
	margin-bottom: 8px !important;
}

.caption {
	margin-left: var(--feather-spacing-xl);
	margin-top: -8px;
	font-size: 12px;
	color: var(--feather-secondary-text-on-surface);
	font-style: italic;
}

.title-row {
	display: flex;
	align-items: center;
	gap: 6px;
}

.icon-btn {
	display: inline-flex;
	align-items: center;
	justify-content: center;
	background: transparent;
	border: none;
	padding: 2px;
	color: var(--feather-secondary-text-on-surface);
	font-size: 18px;
	cursor: pointer;
	border-radius: 50%;

	&:hover {
		color: var(--feather-primary-text-on-surface);
		background: var(--feather-shade-3);
	}

	&:focus-visible {
		outline: 2px solid var(--feather-secondary);
		outline-offset: 1px;
	}
}

.help-icon {
	cursor: help;
}

.help-popover {
	margin-top: 8px;
	padding: 10px 14px;
	background: var(--feather-elevation-background-1);
	border: 1px solid variables.$border-grey;
	border-radius: 4px;
	font-size: 13px;
	line-height: 1.45;

	ul,
	ol {
		margin: 0;
		padding-left: 18px;
	}

	li + li {
		margin-top: 6px;
	}

	a {
		color: var(--feather-secondary);
		text-decoration: underline;
	}

	.pricing-hint {
		margin: 10px 0 0;
		font-size: 12px;
		color: var(--feather-secondary-text-on-surface);
		font-style: italic;
	}

	.help-intro {
		margin: 0 0 12px;
	}

	code {
		font-family: monospace;
		font-size: 12px;
		background: var(--feather-elevation-background-2);
		padding: 0 4px;
		border-radius: 2px;
	}

	em {
		color: var(--feather-secondary-text-on-surface);
	}
}

.variables {
	display: flex;
	gap: 16px;
	flex-wrap: wrap;
	margin-top: 12px;
}

.variables > * {
	min-width: 180px;
}

.action-row {
	display: flex;
	gap: 12px;
	justify-content: flex-end;
	margin-top: var(--feather-spacing-xxl);
	flex-wrap: wrap;
}

.llm-help {
	font-size: 13px;
	color: var(--feather-secondary-text-on-surface);
	line-height: 1.45;
	margin: 8px 0 12px;
}

.llm-key-row {
	display: flex;
	align-items: flex-end;
	gap: 12px;
	margin-top: 8px;
}

.llm-key-input {
	flex: 1;
	min-width: 240px;
}

.llm-text-input {
	margin-top: 8px;
	max-width: 720px;
}

.llm-field-block {
	margin-top: 12px;
	max-width: 720px;
}

.llm-field-header {
	display: flex;
	align-items: center;
	justify-content: space-between;
	gap: 12px;
}

.llm-field-label {
	font-size: 14px;
	font-weight: 600;
	color: var(--feather-primary-text-on-surface);
}

.llm-field-actions {
	display: flex;
	align-items: center;
	gap: 14px;
	flex-wrap: wrap;
}

// Editable combobox: free-text input + a suggestions dropdown toggle.
.llm-combo {
	position: relative;
	max-width: 720px;
	margin-top: 8px;
}

.llm-combo-input {
	width: 100%;

	:deep(input) {
		padding-right: 36px; // room for the toggle
	}
}

.llm-combo-toggle {
	position: absolute;
	top: 0;
	right: 0;
	height: 38px;
	width: 34px;
	display: inline-flex;
	align-items: center;
	justify-content: center;
	background: transparent;
	border: none;
	cursor: pointer;
	color: var(--feather-secondary-text-on-surface);
	font-size: 20px;

	&:hover {
		color: var(--feather-primary-text-on-surface);
	}
}

.llm-combo-menu {
	position: absolute;
	z-index: 20;
	top: 42px;
	left: 0;
	right: 0;
	margin: 0;
	padding: 4px 0;
	list-style: none;
	max-height: 320px;
	overflow-y: auto;
	background: var(--feather-surface);
	border: 1px solid var(--feather-border-on-surface);
	border-radius: 4px;
	box-shadow: 0 4px 14px rgba(0, 0, 0, 0.18);
}

.llm-combo-hint {
	padding: 6px 12px;
	font-size: 11px;
	font-style: italic;
	color: var(--feather-secondary-text-on-surface);
}

.llm-combo-item {
	display: flex;
	flex-direction: column;
	gap: 2px;
	padding: 7px 12px;
	cursor: pointer;

	&:hover {
		background: var(--feather-shade-4);
	}

	code {
		font-family: monospace;
		font-size: 12px;
	}
}

.llm-combo-item-main {
	font-size: 13px;
	color: var(--feather-primary-text-on-surface);
}

.llm-combo-item-sub {
	font-size: 11px;
	color: var(--feather-secondary-text-on-surface);
}

.config-panel {
	padding-top: 8px;
}

.llm-prompt-block {
	margin-top: 16px;
	max-width: 860px;
}

.llm-prompt-header {
	display: flex;
	align-items: center;
	justify-content: space-between;
	gap: 12px;
}

.llm-prompt-label {
	font-size: 14px;
	font-weight: 600;
	color: var(--feather-primary-text-on-surface);
}

.llm-prompt-reset {
	display: inline-flex;
	align-items: center;
	gap: 4px;
	background: none;
	border: none;
	color: var(--feather-secondary);
	font-size: 12px;
	cursor: pointer;
	padding: 0;

	.reset-inline-icon {
		font-size: 16px;
	}

	&:hover:not(:disabled) {
		text-decoration: underline;
	}

	&:disabled {
		color: var(--feather-disabled-text-on-surface);
		cursor: default;
	}
}

.llm-prompt-help {
	font-size: 12px;
	color: var(--feather-secondary-text-on-surface);
	line-height: 1.4;
	margin: 4px 0 8px;
}

.llm-prompt-textarea {
	width: 100%;

	:deep(textarea) {
		font-family: monospace;
		font-size: 12px;
		line-height: 1.45;
	}
}

.llm-key-match-hint {
	font-size: 12px;
	color: var(--feather-secondary-text-on-surface);
	line-height: 1.4;
	margin: 4px 0 8px;

	code {
		background: var(--feather-elevation-background-2);
		padding: 0 3px;
		border-radius: 3px;
	}
}

.llm-validate-row {
	display: flex;
	align-items: center;
	gap: 12px;
	margin-top: 8px;
	flex-wrap: wrap;
}

.llm-validate-result {
	display: inline-flex;
	align-items: center;
	gap: 6px;
	font-size: 13px;

	.result-icon {
		font-size: 18px;
	}

	&.is-ok {
		color: var(--feather-success); // green-800
		.result-icon {
			color: var(--feather-success); // green-600
		}
	}

	&.is-error {
		color: var(--feather-error); // red-700
		.result-icon {
			color: var(--feather-error); // red-600
		}
	}
}

// ALEC-310: the standing "validated / not validated" line under the key row.
.llm-validation-status {
	display: flex;
	align-items: center;
	gap: 6px;
	margin-top: 8px;
	font-size: 13px;

	.result-icon {
		font-size: 18px;
	}

	&.is-ok {
		color: var(--feather-success);
	}

	&.is-warn {
		color: var(--feather-warning);
	}
}

// ALEC-310: the other tabs while an edited setup is unvalidated (clicks on
// them are swallowed by guardTabSwitch; this is the grayed-out look).
:deep(.tab-locked .tab) {
	opacity: 0.45;
	cursor: not-allowed;
}

// ALEC-310: an LLM feature is selected but its setup is not validated. The
// single message for that state (the engine tab carries no second one).
.llm-not-validated-banner {
	display: flex;
	align-items: center;
	gap: 8px;
	margin: 16px 0 20px;
	padding: 12px 14px;
	border-left: 3px solid var(--feather-error);
	background: var(--feather-surface-light);
	color: var(--feather-error);
	font-size: 13px;
	line-height: 1.5;

	.result-icon {
		font-size: 18px;
		color: var(--feather-error);
		flex-shrink: 0;
	}
}

// ALEC-310: the hint under the LLM Based radio lines up with the radio's label
// text (Feather draws the control 2.25rem wide, pulled 0.5rem left).
.llm-engine-hint {
	margin-left: 1.75rem;
	margin-top: 2px;
}

// ALEC-310: "Remove LLM configuration" sits right under the Clear Key button
// (right-aligned with it); its caption reads up to it from the left.
.llm-remove-row {
	display: flex;
	align-items: center;
	justify-content: flex-end;
	flex-wrap: wrap;
	gap: 12px;
	margin-top: 8px;

	.llm-remove-caption {
		margin: 0;
		text-align: right;
	}
}

// ALEC-310: shown while an edited setup is unvalidated (tabs + Save locked).
.llm-setup-locked {
	display: flex;
	align-items: center;
	flex-wrap: wrap;
	gap: 12px;
	margin-top: 8px;
	padding: 8px 12px;
	border-left: 3px solid var(--feather-warning);
	background: var(--feather-surface-light);
	font-size: 13px;
}

.llm-key-saved {
	display: flex;
	align-items: center;
	gap: 8px;
	margin-top: 8px;
	font-size: 13px;
	color: var(--feather-success); // green-800

	.saved-icon {
		font-size: 18px;
		color: var(--feather-success); // green-600
	}
}

.llm-usage {
	margin-top: 14px;
	padding-top: 12px;
	border-top: 1px dashed var(--feather-border-on-surface);
}

.usage-summary {
	display: flex;
	align-items: baseline;
	gap: 8px;
	flex-wrap: wrap;
	font-size: 13px;
}

.usage-label {
	color: var(--feather-secondary-text-on-surface);
	font-weight: 600;
}

.usage-tokens {
	color: var(--feather-primary-text-on-surface);
	font-weight: 700;
}

.usage-cost {
	color: var(--feather-secondary-text-on-surface);
}

.usage-toggle {
	margin-left: auto;
	background: none;
	border: none;
	color: var(--feather-secondary);
	font-size: 12px;
	cursor: pointer;
	padding: 0;

	&:hover {
		text-decoration: underline;
	}
}

.usage-details {
	margin: 10px 0 0;
	display: grid;
	grid-template-columns: repeat(2, 1fr);
	gap: 6px 24px;
	font-size: 13px;

	> div {
		display: flex;
		justify-content: space-between;
	}

	dt {
		color: var(--feather-secondary-text-on-surface);
		margin: 0;
	}

	dd {
		margin: 0;
		font-weight: 600;
	}

	.muted {
		font-weight: 400;
		color: var(--feather-disabled-text-on-surface);
		margin-left: 4px;
	}

	.pricing-note {
		grid-column: 1 / -1;
		display: block;
		font-size: 11px;
		color: var(--feather-disabled-text-on-surface);
		font-style: italic;
		margin-top: 4px;
	}
}

.icon {
	font-size: 19px;
	margin-right: 8px;
}
</style>

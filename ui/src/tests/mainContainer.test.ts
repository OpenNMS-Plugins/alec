import { test, expect, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import MainContainer from '@/containers/MainContainer.vue'
import { createTestingPinia } from '@pinia/testing'
import { useUserStore } from '@/store/useUserStore'

const mountMain = () => {
	const wrapper = mount(MainContainer, {
		global: {
			plugins: [createTestingPinia({ createSpy: vi.fn })],
			stubs: { 'router-view': true }
		}
	} as any) as any
	return { wrapper, store: useUserStore() }
}

test('No clustering banner while LLM clustering keeps up', async () => {
	const { wrapper, store } = mountMain()
	store.clusterStatus = { warnings: [] } as any
	await flushPromises()
	expect(store.getClusterStatus).toHaveBeenCalled()
	expect(wrapper.find('[data-test="llm-cluster-status-banner"]').exists()).toBe(false)
})

test('Clustering banner lists the warnings the engine reports', async () => {
	const { wrapper, store } = mountMain()
	store.clusterStatus = {
		warnings: [
			'The last clustering request timed out after 120 seconds (2 in a row), so no new grouping was applied. Raise the timeout or lower the maximum alarms.',
			'150 of 350 active alarms were left out of the last clustering request because of the maximum alarms limit (200). Only the most recent alarms are clustered.'
		]
	} as any
	await flushPromises()
	const banner = wrapper.find('[data-test="llm-cluster-status-banner"]')
	expect(banner.exists()).toBe(true)
	expect(banner.text()).toContain('timed out after 120 seconds (2 in a row)')
	expect(banner.text()).toContain('150 of 350 active alarms were left out')
	expect(banner.text()).toContain('Request limits')
})

test('Clustering banner points at LLM Setup when the endpoint fails', async () => {
	const { wrapper, store } = mountMain()
	store.clusterStatus = {
		lastOutcome: 'HTTP_ERROR',
		alarmsOmitted: 0,
		warnings: ['The last clustering request failed: HTTP 401.']
	} as any
	await flushPromises()
	const banner = wrapper.find('[data-test="llm-cluster-status-banner"]')
	expect(banner.text()).toContain('HTTP 401')
	expect(banner.text()).toContain('LLM Setup')
	expect(banner.text()).not.toContain('Request limits')
})

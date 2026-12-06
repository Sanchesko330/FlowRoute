package main

import "testing"

func TestTeamsWorkerPlanPreservesRequestedPower(t *testing.T) {
	for requested, want := range map[int]int{0: 1, 1: 1, 9: 9, 32: 32, 54: 54, 162: 54} {
		if got := teamsWorkerPlan(requested); got != want {
			t.Fatalf("teamsWorkerPlan(%d) = %d, want %d", requested, got, want)
		}
	}
}

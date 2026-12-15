package reconcile_test

import (
	"context"
	"errors"
	"slices"
	"testing"
	"time"

	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/reconcile"
)

var now = time.Date(2026, 12, 13, 12, 0, 0, 0, time.UTC)

type fakeAPI struct {
	actors []reconcile.Actor
	calls  []string
	fail   map[string]error
}

func (f *fakeAPI) List(context.Context) ([]reconcile.Actor, error) {
	if err := f.fail["list"]; err != nil {
		return nil, err
	}
	return f.actors, nil
}

func (f *fakeAPI) Suspend(_ context.Context, name string) error {
	f.calls = append(f.calls, "suspend "+name)
	return f.fail["suspend "+name]
}

func (f *fakeAPI) Tombstone(_ context.Context, name, uid string) error {
	f.calls = append(f.calls, "tombstone "+name+" "+uid)
	return f.fail["tombstone "+name]
}

func (f *fakeAPI) Delete(_ context.Context, name, uid string, version int64) error {
	f.calls = append(f.calls, "delete "+name+" "+uid)
	_ = version
	return f.fail["delete "+name]
}

type fakeStatus struct {
	activity map[string]reconcile.Activity
	errs     map[string]error
	asked    []string
}

func (f *fakeStatus) Status(_ context.Context, name string) (reconcile.Activity, error) {
	f.asked = append(f.asked, name)
	if err := f.errs[name]; err != nil {
		return reconcile.Activity{}, err
	}
	return f.activity[name], nil
}

func newReconciler(api *fakeAPI, status *fakeStatus) *reconcile.Reconciler {
	return &reconcile.Reconciler{
		API:    api,
		Status: status,
		Config: reconcile.Config{
			IdleTimeout:        2 * time.Minute,
			Lifetime:           7 * 24 * time.Hour,
			TombstoneRetention: 24 * time.Hour,
		},
		Now: func() time.Time { return now },
	}
}

func actor(name string, state reconcile.State) reconcile.Actor {
	return reconcile.Actor{
		Name: name, UID: "uid-" + name, Version: 3,
		Created: now.Add(-time.Hour), Updated: now.Add(-time.Minute), State: state,
	}
}

func TestSuspendsAnIdleRunningActor(t *testing.T) {
	api := &fakeAPI{actors: []reconcile.Actor{actor("idle", reconcile.StateRunning)}}
	status := &fakeStatus{activity: map[string]reconcile.Activity{"idle": {LastActivity: now.Add(-2 * time.Minute)}}}

	result, err := newReconciler(api, status).Pass(context.Background())

	if err != nil || result.Suspended != 1 || !slices.Equal(api.calls, []string{"suspend idle"}) {
		t.Fatalf("result=%+v err=%v calls=%v", result, err, api.calls)
	}
}

func TestLeavesBusyAndRecentlyActiveActorsRunning(t *testing.T) {
	api := &fakeAPI{actors: []reconcile.Actor{actor("busy", reconcile.StateRunning), actor("recent", reconcile.StateRunning)}}
	status := &fakeStatus{activity: map[string]reconcile.Activity{
		"busy":   {LastActivity: now.Add(-time.Hour), Busy: true},
		"recent": {LastActivity: now.Add(-119 * time.Second)},
	}}

	result, _ := newReconciler(api, status).Pass(context.Background())

	if len(api.calls) != 0 || result.Suspended != 0 || result.Running != 2 {
		t.Fatalf("calls=%v result=%+v", api.calls, result)
	}
}

func TestNeverAsksASuspendedActorForItsStatus(t *testing.T) {
	// A request through the router would resume it.
	api := &fakeAPI{actors: []reconcile.Actor{actor("asleep", reconcile.StateSuspended), actor("other", reconcile.StateOther)}}
	status := &fakeStatus{}

	newReconciler(api, status).Pass(context.Background())

	if len(status.asked) != 0 || len(api.calls) != 0 {
		t.Fatalf("asked=%v calls=%v", status.asked, api.calls)
	}
}

func TestAnUnreadableStatusLeavesTheActorAlone(t *testing.T) {
	api := &fakeAPI{actors: []reconcile.Actor{actor("flaky", reconcile.StateRunning)}}
	status := &fakeStatus{errs: map[string]error{"flaky": errors.New("router 503")}}

	result, err := newReconciler(api, status).Pass(context.Background())

	if err != nil || len(api.calls) != 0 || result.Errors["status"] != 1 {
		t.Fatalf("err=%v calls=%v result=%+v", err, api.calls, result)
	}
}

func TestTombstonesAndSuspendsAnExpiredRunningActorWithoutAskingItsStatus(t *testing.T) {
	old := actor("old", reconcile.StateRunning)
	old.Created = now.Add(-7*24*time.Hour - time.Second)
	api := &fakeAPI{actors: []reconcile.Actor{old}}
	status := &fakeStatus{}

	result, _ := newReconciler(api, status).Pass(context.Background())

	want := []string{"tombstone old uid-old", "suspend old"}
	if !slices.Equal(api.calls, want) || result.Tombstoned != 1 || len(status.asked) != 0 {
		t.Fatalf("calls=%v want %v; result=%+v asked=%v", api.calls, want, result, status.asked)
	}
}

func TestTombstonesAnExpiredSuspendedActorWithoutSuspending(t *testing.T) {
	old := actor("old", reconcile.StateSuspended)
	old.Created = now.Add(-8 * 24 * time.Hour)
	api := &fakeAPI{actors: []reconcile.Actor{old}}

	newReconciler(api, &fakeStatus{}).Pass(context.Background())

	if !slices.Equal(api.calls, []string{"tombstone old uid-old"}) {
		t.Fatalf("calls=%v", api.calls)
	}
}

func TestActorAtExactlyItsLifetimeIsNotExpired(t *testing.T) {
	edge := actor("edge", reconcile.StateSuspended)
	edge.Created = now.Add(-7 * 24 * time.Hour)
	api := &fakeAPI{actors: []reconcile.Actor{edge}}

	newReconciler(api, &fakeStatus{}).Pass(context.Background())

	if len(api.calls) != 0 {
		t.Fatalf("calls=%v", api.calls)
	}
}

func TestDeletesATombstonePastItsRetentionAndKeepsANewerOne(t *testing.T) {
	stale := actor("stale", reconcile.StateSuspended)
	stale.Tombstoned, stale.Updated = true, now.Add(-24*time.Hour-time.Second)
	fresh := actor("fresh", reconcile.StateSuspended)
	fresh.Tombstoned, fresh.Updated = true, now.Add(-23*time.Hour)
	api := &fakeAPI{actors: []reconcile.Actor{stale, fresh}}

	result, _ := newReconciler(api, &fakeStatus{}).Pass(context.Background())

	if !slices.Equal(api.calls, []string{"delete stale uid-stale"}) || result.Deleted != 1 {
		t.Fatalf("calls=%v result=%+v", api.calls, result)
	}
}

func TestSuspendsATombstoneThatStillRuns(t *testing.T) {
	ghost := actor("ghost", reconcile.StateRunning)
	ghost.Tombstoned = true
	status := &fakeStatus{}
	api := &fakeAPI{actors: []reconcile.Actor{ghost}}

	newReconciler(api, status).Pass(context.Background())

	if !slices.Equal(api.calls, []string{"suspend ghost"}) || len(status.asked) != 0 {
		t.Fatalf("calls=%v asked=%v", api.calls, status.asked)
	}
}

func TestOneFailureDoesNotStopThePass(t *testing.T) {
	a, b := actor("a", reconcile.StateRunning), actor("b", reconcile.StateRunning)
	api := &fakeAPI{actors: []reconcile.Actor{a, b}, fail: map[string]error{"suspend a": errors.New("unavailable")}}
	idle := reconcile.Activity{LastActivity: now.Add(-time.Hour)}
	status := &fakeStatus{activity: map[string]reconcile.Activity{"a": idle, "b": idle}}

	result, err := newReconciler(api, status).Pass(context.Background())

	if err != nil || result.Suspended != 1 || result.Errors["suspend"] != 1 {
		t.Fatalf("err=%v result=%+v calls=%v", err, result, api.calls)
	}
}

func TestAFailedListIsReturned(t *testing.T) {
	api := &fakeAPI{fail: map[string]error{"list": errors.New("unavailable")}}

	if _, err := newReconciler(api, &fakeStatus{}).Pass(context.Background()); err == nil {
		t.Fatal("want the list error")
	}
}

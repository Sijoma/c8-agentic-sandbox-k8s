// Package reconcile decides, once per pass, what the sandbox controller does with each actor of an atespace
// (SPEC.md section 8): suspend idle running actors, tombstone actors past their lifetime, and delete tombstones after
// their retention.
package reconcile

import (
	"context"
	"time"
)

// TombstoneLabel marks an ended sandbox in an actor's worker selector. The connector uses the same label.
const TombstoneLabel = "camunda.io/tombstone"

// State is the part of an actor's lifecycle state the controller acts on.
type State int

const (
	StateOther State = iota
	StateRunning
	StateSuspended
)

// Actor is what the controller reads from an actor.
type Actor struct {
	Name       string
	UID        string
	Version    int64
	Created    time.Time
	Updated    time.Time
	State      State
	Tombstoned bool
}

// API is the actor operations the controller needs, in one atespace.
type API interface {
	List(ctx context.Context) ([]Actor, error)
	// Suspend suspends a running actor with synchronous durability.
	Suspend(ctx context.Context, name string) error
	// Tombstone sets the tombstone worker selector on the actor with this name and uid.
	Tombstone(ctx context.Context, name, uid string) error
	// Delete deletes the actor only if it still has this uid and version.
	Delete(ctx context.Context, name, uid string, version int64) error
}

// Activity is what sandboxd reports from GET /v1/status.
type Activity struct {
	LastActivity time.Time
	Busy         bool
}

// Status reads an actor's sandboxd status through the router. A request through the router resumes a suspended
// actor, so the reconciler calls it only for running actors.
type Status interface {
	Status(ctx context.Context, name string) (Activity, error)
}

// Config is the policy of one atespace.
type Config struct {
	IdleTimeout        time.Duration
	Lifetime           time.Duration
	TombstoneRetention time.Duration
}

// Result counts what one pass did. Errors do not stop a pass; they are counted per operation.
type Result struct {
	Actors     int
	Running    int
	Suspended  int
	Tombstoned int
	Deleted    int
	Errors     map[string]int
}

// Reconciler runs passes over one atespace.
type Reconciler struct {
	API    API
	Status Status
	Config Config
	Now    func() time.Time
}

// Pass lists the actors once and acts on each. It returns an error only if the list fails.
func (r *Reconciler) Pass(ctx context.Context) (Result, error) {
	result := Result{Errors: map[string]int{}}
	actors, err := r.API.List(ctx)
	if err != nil {
		result.Errors["list"]++
		return result, err
	}
	now := r.Now()
	result.Actors = len(actors)
	for _, actor := range actors {
		if actor.State == StateRunning {
			result.Running++
		}
		switch {
		case actor.Tombstoned:
			r.tombstoned(ctx, actor, now, &result)
		case now.After(actor.Created.Add(r.Config.Lifetime)):
			r.expired(ctx, actor, &result)
		case actor.State == StateRunning:
			r.running(ctx, actor, now, &result)
		}
	}
	return result, nil
}

// tombstoned deletes a tombstone after its retention, and suspends one that still runs. The retention counts from
// the actor's last update, which is the tombstone or a later suspend.
func (r *Reconciler) tombstoned(ctx context.Context, actor Actor, now time.Time, result *Result) {
	if actor.State == StateRunning {
		r.suspend(ctx, actor.Name, result)
		return
	}
	if now.Sub(actor.Updated) <= r.Config.TombstoneRetention {
		return
	}
	if err := r.API.Delete(ctx, actor.Name, actor.UID, actor.Version); err != nil {
		result.Errors["delete"]++
		return
	}
	result.Deleted++
}

// expired ends a sandbox past its lifetime: tombstone first, so no request can resume it, then suspend.
func (r *Reconciler) expired(ctx context.Context, actor Actor, result *Result) {
	if err := r.API.Tombstone(ctx, actor.Name, actor.UID); err != nil {
		result.Errors["tombstone"]++
		return
	}
	result.Tombstoned++
	if actor.State == StateRunning {
		r.suspend(ctx, actor.Name, result)
	}
}

// running suspends an actor whose sandboxd is not busy and has been idle for the idle timeout. An unreadable status
// is counted and the actor left alone.
func (r *Reconciler) running(ctx context.Context, actor Actor, now time.Time, result *Result) {
	activity, err := r.Status.Status(ctx, actor.Name)
	if err != nil {
		result.Errors["status"]++
		return
	}
	if activity.Busy || now.Sub(activity.LastActivity) < r.Config.IdleTimeout {
		return
	}
	r.suspend(ctx, actor.Name, result)
}

func (r *Reconciler) suspend(ctx context.Context, name string, result *Result) {
	if err := r.API.Suspend(ctx, name); err != nil {
		result.Errors["suspend"]++
		return
	}
	result.Suspended++
}
